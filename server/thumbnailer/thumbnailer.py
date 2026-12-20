"""Socket-activated, single-job thumbnail renderer for the Migi file store."""

import io
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import sys
import tempfile
import textwrap
import zipfile
import xml.etree.ElementTree as ET

from PIL import Image, ImageDraw, ImageFont, ImageOps

EDGE = 320
MAX_BYTES = 256 << 10
Image.MAX_IMAGE_PIXELS = 32_000_000
ASSETS = Path(__file__).resolve().parent
ORIGIN = 'https://preview.invalid/'
MEDIA_FORMATS = 'mov,matroska,webm,avi,mp3,ogg,flac,wav,aac'


def jpeg(image):
    image.thumbnail((EDGE, EDGE), Image.Resampling.LANCZOS)
    output = io.BytesIO()
    background = Image.new('RGB', image.size, '#192231')
    rgba = image.convert('RGBA')
    background.paste(rgba, mask=rgba.getchannel('A'))
    background.save(output, 'JPEG', quality=85)
    if output.tell() > MAX_BYTES:
        raise ValueError('oversized thumbnail')
    return output.getvalue()


def convert(command):
    data = subprocess.run(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, check=True, timeout=7).stdout
    return Image.open(io.BytesIO(data), formats=['PNG', 'JPEG'])


def media(path, kind):
    args = ['ffmpeg', '-nostdin', '-v', 'error', '-threads', '1', '-filter_threads', '1',
            '-protocol_whitelist', 'file,pipe', '-format_whitelist', MEDIA_FORMATS]
    if kind == 'Audio':
        # Downsample a bounded excerpt before constructing the waveform.
        graph = ('atrim=duration=60,aresample=4000,aformat=channel_layouts=mono,'
                 'showwavespic=s=320x160:colors=0x8dbaff:scale=sqrt,format=rgba')
        args += ['-i', path, '-filter_complex_threads', '1', '-filter_complex', graph]
    elif kind == 'Video':
        args += ['-i', path, '-map', '0:v:0', '-vf',
                 'scale=320:320:force_original_aspect_ratio=decrease,thumbnail=12']
    else:
        args = ['ffmpeg', '-nostdin', '-v', 'error', '-threads', '1', '-protocol_whitelist', 'file,pipe',
                '-f', 'exr_pipe', '-i', path, '-vf', 'scale=320:320:force_original_aspect_ratio=decrease']
    return convert(args + ['-frames:v', '1', '-threads', '1', '-f', 'image2pipe', '-c:v', 'png', 'pipe:1'])


def text_page(text):
    page = Image.new('RGB', (320, 320), '#f5f7fb')
    draw = ImageDraw.Draw(page)
    font = ImageFont.truetype('DejaVuSans.ttf', 17)
    y = 12
    for line in text.splitlines():
        for part in textwrap.wrap(line[:400], width=26) or ['']:
            draw.text((12, y), part, font=font, fill='#1d304a')
            y += 23
            if y > 294:
                return page
    return page


def archive(path):
    # Read embedded Office/ODF covers or list entries. Never extract paths.
    with zipfile.ZipFile(path) as z:
        for name in ('docProps/thumbnail.jpeg', 'docProps/thumbnail.png', 'Thumbnails/thumbnail.png'):
            if name in z.NameToInfo and z.getinfo(name).file_size <= 4 << 20:
                cover = Image.open(io.BytesIO(z.read(name)), formats=['JPEG', 'PNG'])
                if cover.convert('L').getextrema()[0] < 245:
                    return cover
        for name in ('ppt/slides/slide1.xml', 'word/document.xml', 'xl/sharedStrings.xml', 'content.xml'):
            if name in z.NameToInfo and z.getinfo(name).file_size <= 2 << 20:
                root = ET.fromstring(z.read(name))
                return text_page(' '.join(t.strip() for t in root.itertext() if t.strip())[:8192])
        return text_page('\n'.join(item.filename for item in z.infolist()[:18]))


class Renderer:
    def __init__(self):
        self.playwright = self.browser = None

    def close(self):
        if self.playwright:
            self.playwright.stop()

    def web(self, path, kind):
        if not self.playwright:
            from playwright.sync_api import sync_playwright
            self.playwright = sync_playwright().start()
        if not self.browser or not self.browser.is_connected():
            self.browser = self.playwright.chromium.launch(
                headless=True, args=['--enable-unsafe-swiftshader', '--disable-background-networking'])
        model = kind == 'GLB'
        size = 360 if model else 840
        page = self.browser.new_page(viewport={'width': size, 'height': size},
                                     service_workers='block', accept_downloads=False)
        try:
            page.set_default_timeout(12000)

            def serve(route):
                url = route.request.url
                if url == ORIGIN:
                    policy = ("default-src 'none'; img-src data: blob:; font-src data:; frame-src blob:; "
                              "style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'")
                    if model:
                        policy += "; script-src 'self'; connect-src blob: data:"
                    route.fulfill(content_type='text/html', headers={'Content-Security-Policy': policy},
                                  body='<style>body{margin:0}canvas,iframe,img{border:0;width:100%;height:100vh;'
                                       'object-fit:contain}canvas{background:#26334a}</style>'
                                       '<body><input hidden type=file id="source">')
                elif model and url in (ORIGIN + 'glb.js', ORIGIN + 'three-viewer.min.js'):
                    route.fulfill(path=ASSETS / url.split('/')[-1], content_type='text/javascript')
                else:
                    route.abort()

            page.route('**/*', serve)
            page.goto(ORIGIN)
            # Let Chromium read the local file directly. Passing 100 MiB through
            # Playwright's JSON protocol would create multiple base64 copies.
            page.set_input_files('#source', path)
            page.evaluate("""async kind => {
                const input = document.getElementById('source');
                const type = {HTML: 'text/html;charset=utf-8', SVG: 'image/svg+xml', GLB: 'model/gltf-binary'}[kind];
                const url = URL.createObjectURL(new Blob([input.files[0]], {type}));
                input.remove();
                if (kind === 'GLB') {
                    const {showModel} = await import('./glb.js');
                    await showModel(document.body, url, new AbortController().signal);
                    return;
                }
                const el = document.createElement(kind === 'HTML' ? 'iframe' : 'img');
                if (kind === 'HTML') el.setAttribute('sandbox', '');
                await new Promise((resolve, reject) => {
                    el.onload = resolve;
                    el.onerror = reject;
                    el.src = url;
                    document.body.append(el);
                });
            }""", kind)
            screenshot = page.screenshot(animations='disabled', timeout=12000)
            return Image.open(io.BytesIO(screenshot))
        finally:
            page.close()

    def render(self, path, kind):
        if kind in ('GLB', 'HTML', 'SVG'):
            if path.stat().st_size > 100 << 20:
                raise ValueError('document too large')
            image = self.web(path, kind)
        elif kind in ('Video', 'Audio'):
            image = media(path, kind)
        elif kind == 'PDF':
            image = convert(['pdftoppm', '-singlefile', '-f', '1', '-l', '1', '-scale-to', '320', '-png', path])
        elif kind == 'Text':
            with path.open('rb') as stream:
                image = text_page(stream.read(8192).decode('utf-8', 'replace'))
        elif kind == 'ZIP':
            image = archive(path)
        elif kind == 'Archive':
            with subprocess.Popen(['7z', 'l', '-ba', '-slt', '-p-', '--', path], stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL) as command:
                data = command.stdout.read(65536)
                command.kill()
            entries = re.findall(r'^Path = (.+)$', data.decode('utf-8', 'replace'), re.MULTILINE)
            if not entries:
                raise ValueError('empty archive')
            image = text_page('\n'.join(entries[:18]))
        elif kind in ('STEP', 'IGES', 'STL'):
            with tempfile.TemporaryDirectory() as folder:
                target = Path(folder) / 'model.glb'
                subprocess.run([sys.executable, Path(__file__).with_name('cad.py'), kind, path, target],
                               stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, check=True, timeout=12)
                image = self.web(target, 'GLB')
        elif kind == 'Blend':
            with tempfile.TemporaryDirectory() as folder:
                target = Path(folder) / 'cover.png'
                subprocess.run(['blender-thumbnailer', path, target], stdin=subprocess.DEVNULL,
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=6)
                image = Image.open(io.BytesIO(target.read_bytes()), formats=['PNG'])
        elif kind == 'Raster':
            with path.open('rb') as stream:
                if stream.read(4) == b'\x76\x2f\x31\x01':
                    image = media(path, kind)
                else:
                    image = ImageOps.exif_transpose(Image.open(stream, formats=['AVIF','TIFF','ICO','PSD','TGA']))
        else:
            raise ValueError('unsupported file')
        return jpeg(image)


def handle(conn, renderer):
    conn.settimeout(2)
    with conn.makefile('rb') as request:
        match = re.fullmatch(rb'([0-9a-f]{32}) ([A-Za-z0-9]{1,12})\n', request.readline(64))
    if not match:
        return
    path = Path(match[1].decode() + '.blob')
    if not path.is_symlink() and path.is_file():
        conn.sendall(renderer.render(path.absolute(), match[2].decode()))


def main():
    if os.environ.get('LISTEN_PID') != str(os.getpid()) or os.environ.get('LISTEN_FDS') != '1':
        raise SystemExit('Start via migi-thumbnailer.socket')
    # The systemd unit allows only Unix sockets. Fail closed if its address
    # family filter could not be installed by the user service manager.
    for family in (socket.AF_INET, socket.AF_INET6):
        try:
            channel = socket.socket(family)
        except OSError:
            continue
        channel.close()
        raise SystemExit('Missing RestrictAddressFamilies=AF_UNIX')
    renderer = Renderer()
    try:
        with socket.socket(fileno=3) as listener:
            listener.settimeout(45)
            while True:
                try:
                    conn, _ = listener.accept()
                except TimeoutError:
                    break
                with conn:
                    # An unresponsive decoder must not hold up the whole queue.
                    signal.alarm(23)
                    try:
                        handle(conn, renderer)
                    except (BrokenPipeError, ConnectionResetError, FileNotFoundError):
                        pass
                    except Exception as error:
                        print('Cannot render thumbnail:', type(error).__name__, flush=True)
                    finally:
                        signal.alarm(0)
    finally:
        renderer.close()


if __name__ == '__main__':
    main()
