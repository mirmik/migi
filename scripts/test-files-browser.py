"""Chromium checks against the isolated TestBrowserImagePreviewSmoke fixture."""
import argparse
from playwright.sync_api import sync_playwright, expect

parser = argparse.ArgumentParser()
parser.add_argument('--url', required=True)
args = parser.parse_args()

with sync_playwright() as p:
    browser = p.chromium.launch(headless=True, args=['--enable-unsafe-swiftshader'])
    page = browser.new_page(viewport={'width': 1400, 'height': 1000})
    errors = []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.goto(args.url)
    rows = page.locator('.file-row')
    expect(rows).to_have_count(7)
    # Every action must fit in the page, even with long names and expanded metadata.
    for width in (320, 390, 640, 768, 1180, 1400, 1920):
        page.set_viewport_size({'width': width, 'height': 1000})
        for row in rows.all():
            for expanded in (False, True):
                row.locator('details').evaluate('(el, open) => el.open = open', expanded)
                assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth'), width
                assert row.evaluate('(el) => el.scrollWidth <= el.clientWidth'), width
                for action in row.locator('.file-actions a, .file-actions button').all():
                    expect(action).to_be_visible()
                    box = action.bounding_box()
                    assert box['x'] >= 0 and box['x'] + box['width'] <= width, (width, box)
        rows.locator('details').evaluate_all('(elements) => elements.forEach(el => el.open = false)')
    # Disclosure works without extra JavaScript; downloading a regular file still works.
    rows.last.locator('summary').click()
    expect(rows.last.locator('dd').nth(1)).to_contain_text('agent:long-source')
    rows.last.locator('summary').click()
    with page.expect_download() as download_info:
        rows.last.locator('.file-download').click()
    download = download_info.value
    assert download.failure() is None
    with open(download.path(), 'rb') as downloaded:
        assert downloaded.read() == b'note'
    page.set_viewport_size({'width': 1400, 'height': 1000})
    thumbs = page.locator('.image-preview-link')
    expect(thumbs).to_have_count(2)
    expect(page.locator('.file-thumbnail')).to_have_count(7)
    assert page.locator('.file-thumbnail img').evaluate_all(
        "(images) => images.every(img => img.loading === 'lazy' && img.src.endsWith('/thumbnail'))")
    # Simulate the worker response while using the real preview routes.
    page.route('**/text/thumbnail', lambda route: route.fulfill(
        response=page.request.get(args.url + 'picture/thumbnail')))
    page.reload()
    text_thumb = rows.last.locator('[data-thumbnail]')
    expect(text_thumb).to_be_enabled()
    text_thumb.click()
    expect(page.locator('#file-stage .thumbnail-only')).to_be_visible()
    page.locator('#file-close').click()
    page.wait_for_function('() => document.querySelector(".file-thumbnail img").naturalWidth === 320')
    expect(thumbs.nth(1).locator('img')).to_be_hidden()
    expect(thumbs.nth(1).locator('span')).to_be_visible()
    thumbs.first.click()
    expect(page.locator('#file-stage img')).to_be_visible()
    page.locator('#file-close').click()
    links = page.locator('.image-preview-link')
    expect(links).to_have_count(2)
    dialog = page.locator('#file-viewer')
    links.first.click()
    expect(dialog).to_be_visible()
    expect(page.locator('#file-title')).to_have_text('Picture <img src=x onerror=alert(1)>.png')
    expect(page.locator('#file-title img')).to_have_count(0)
    picture = page.locator('#file-stage img')
    expect(picture).to_be_visible()
    expect(page.locator('#file-status')).to_be_hidden()
    assert picture.evaluate('(img) => img.naturalWidth') == 1600
    picture.click()
    expect(picture).to_have_class('actual-size')
    picture.click()
    expect(picture).not_to_have_class('actual-size')
    assert page.locator('#file-download').get_attribute('href') == '../files/picture/content'
    page.keyboard.press('Escape')
    expect(dialog).not_to_be_visible()
    expect(picture).to_have_count(0)
    expect(links.first).to_be_focused()
    links.nth(1).click()
    expect(page.locator('#file-status')).to_contain_text('Cannot display')
    page.locator('#file-close').click()
    expect(dialog).not_to_be_visible()
    links.first.click()
    expect(picture).to_be_visible()
    expect(page.locator('#file-status')).to_be_hidden()
    # A pending load can be closed and another image opened without stale events.
    page.locator('#file-close').click()
    # Give this request a distinct URL to avoid reuse of Chromium's decoded image.
    links.first.evaluate("el => el.href += '?cancel'")
    page.route('**/picture/preview?cancel', lambda route: route.abort())
    links.first.click()
    expect(page.locator('#file-status')).to_contain_text('Cannot display')
    page.locator('#file-close').click()
    links.first.evaluate("el => el.href = el.href.split('?')[0]")
    page.set_viewport_size({'width': 390, 'height': 844})
    links.first.click()
    expect(picture).to_be_visible()
    assert dialog.evaluate('(el) => el.getBoundingClientRect().width') <= 390
    assert picture.evaluate('(el) => el.getBoundingClientRect().width') <= 390
    # Close by tapping the backdrop.
    page.mouse.click(2, 2)
    expect(dialog).not_to_be_visible()
    # HTML supports inline interactions but cannot access the admin document.
    close = page.locator('#file-close')
    # The HTML thumbnail fallback still opens the document if rendering failed.
    report_thumb = page.get_by_role('button', name='Preview Report.html')
    expect(report_thumb.locator('span')).to_be_visible()
    report_thumb.click()
    frame = page.frame_locator('#file-stage iframe')
    expect(frame.locator('p')).to_have_text('Документ')
    expect(frame.locator('output')).to_have_text('Wasm ready')
    frame.locator('button').click()
    expect(frame.locator('button')).to_have_text('OK')
    assert frame.locator('body').evaluate("""() => {
        try { return !parent.document; } catch (e) { return e.name === 'SecurityError'; }
    }""")
    assert frame.locator('body').evaluate("""async () => {
        try { await fetch('/blocked'); return false; } catch { return true; }
    }""")
    expect(page.locator('#file-download')).to_have_attribute('href', '../files/report/content')
    close.click()
    expect(page.locator('iframe')).to_have_count(0)

    page.get_by_role('button', name='View Clip.mp4', exact=True).click()
    video = page.locator('#file-stage video')
    expect(video).to_be_visible()
    expect(page.locator('#file-status')).to_be_hidden()
    assert video.evaluate('(el) => el.controls && el.duration === 2')
    video.evaluate('(el) => el.play()')
    video.evaluate('(el) => { el.currentTime = 1; }')
    page.wait_for_function('document.querySelector("video").currentTime > 1')
    close.click()
    expect(video).to_have_count(0)

    page.set_viewport_size({'width': 1200, 'height': 850})
    page.get_by_role('button', name='Preview Triangle.glb').click()
    canvas = page.locator('#file-stage canvas')
    expect(canvas).to_be_visible(timeout=15000)
    expect(page.locator('#file-status')).to_be_hidden(timeout=15000)
    before = canvas.screenshot()
    canvas.hover()
    page.mouse.down()
    page.mouse.move(730, 430, steps=5)
    page.mouse.up()
    assert canvas.screenshot() != before, 'rotating the model did not change the rendered view'
    page.keyboard.press('Escape')
    expect(canvas).to_have_count(0)
    page.get_by_role('button', name='View External.glb', exact=True).click()
    expect(page.locator('#file-status')).to_contain_text('Cannot display')
    close.click()
    assert not errors, errors
    browser.close()
print('PASS: responsive list 320–1920 px, long name/metadata, visible actions, details, download, thumbnail click/fallback, preview, zoom, escaping, Escape/focus, close, error/recovery, mobile, HTML isolation, MP4 playback and seeking, GLB rotation and external resource rejection, proxy prefix')
