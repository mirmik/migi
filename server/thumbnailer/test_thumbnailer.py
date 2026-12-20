"""Integration checks with the renderer dependencies in requirements.txt."""

import io
from pathlib import Path
import tempfile
import unittest
import zipfile

from PIL import Image

import thumbnailer


class ThumbnailTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.source = Path(directory.name) / 'source.blob'
        self.renderer = thumbnailer.Renderer()
        self.addCleanup(self.renderer.close)

    def render(self, kind):
        data = self.renderer.render(self.source, kind)
        self.assertLessEqual(len(data), thumbnailer.MAX_BYTES)
        image = Image.open(io.BytesIO(data))
        self.assertEqual(image.format, 'JPEG')
        self.assertLessEqual(max(image.size), thumbnailer.EDGE)
        return image

    def test_static_html(self):
        self.source.write_text('''<!doctype html><style>body{background:#ff0000}</style>
            <script>document.body.style.background='blue'</script>
            <body onload="this.style.background='blue'"></body>''')
        r, g, b = self.render('HTML').getpixel((80, 80))
        self.assertGreater(r, 240)
        self.assertLess(max(g, b), 15)

    def test_svg(self):
        self.source.write_text('''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10">
            <rect width="10" height="10" fill="lime"/></svg>''')
        self.assertGreater(self.render('SVG').getpixel((80, 80))[1], 240)

    def test_text_and_office_fallback(self):
        self.source.write_text('Проверка текстового файла')
        self.assertLess(self.render('Text').convert('L').getextrema()[0], 100)
        white = io.BytesIO()
        Image.new('RGB', (32, 32), 'white').save(white, 'JPEG')
        with zipfile.ZipFile(self.source, 'w') as archive:
            archive.writestr('docProps/thumbnail.jpeg', white.getvalue())
            archive.writestr('ppt/slides/slide1.xml', '<slide><title>Первый слайд</title></slide>')
        self.assertLess(self.render('ZIP').convert('L').getextrema()[0], 100)


if __name__ == '__main__':
    unittest.main()
