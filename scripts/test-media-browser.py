"""Real audio/video playback checks for the isolated Go browser fixtures."""
import argparse
from media_browser_controls import select_setting
import os
import tempfile
from pathlib import Path
from playwright.sync_api import sync_playwright, expect

parser = argparse.ArgumentParser()
parser.add_argument('--url', required=True, help='Isolated Go test fixture URL')
parser.add_argument('--kind', choices=['music', 'video'], default='music')
parser.add_argument('--browser', choices=['chromium', 'firefox'], default=os.environ.get('MIGI_BROWSER_ENGINE', 'chromium'))
args = parser.parse_args()
media = 'video' if args.kind == 'video' else 'audio'
error_id = '#video-error' if args.kind == 'video' else '#music-error'
storage_key = f'migi.{args.kind}.v1'
other_key = 'migi.music.v1' if args.kind == 'video' else 'migi.video.v1'
output = Path(tempfile.mkdtemp(prefix=f'migi-{args.kind}-browser-'))
with sync_playwright() as p:
    # Decode audio for assertions without playing test tones on the host speakers.
    launch_options = {'executable_path': os.environ.get('MIGI_BROWSER_CHROMIUM'), 'args': ['--mute-audio']} if args.browser == 'chromium' else {'firefox_user_prefs': {'media.volume_scale': '0.0'}}
    browser = getattr(p, args.browser).launch(headless=True, **launch_options)
    page = browser.new_page(viewport={'width': 1400, 'height': 1000})
    errors = []
    page.on('pageerror', lambda e: errors.append(str(e)))
    page.goto(args.url)
    page.evaluate('(key) => localStorage.setItem(key, "other-player-state")', other_key)
    expect(page.locator('#library-list button')).to_have_count(2)
    assert page.evaluate(f'document.querySelector("{media}").paused')
    page.get_by_role('button', name='Local album').click()
    expect(page.locator('#queue-list button')).to_have_count(2)
    page.wait_for_function(f'() => !document.querySelector("{media}").paused && document.querySelector("{media}").currentTime > 0.1')
    expect(page.locator('#track-title')).to_have_text('Local track')
    # Playback must decode audio, not just advance a silent video fixture.
    page.wait_for_function(f'() => {{const v = document.querySelector("{media}"); return v.webkitAudioDecodedByteCount > 0 || v.mozHasAudio === true;}}')
    page.locator(media).evaluate('v => {v.pause(); v.currentTime = 1;}')
    page.wait_for_function(f'() => !document.querySelector("{media}").seeking')
    for speed in ['0.25', '3', '2']:
        select_setting(page, '#playback-speed', value=speed)
        assert page.locator(media).evaluate('(v, speed) => v.paused && v.playbackRate === Number(speed) && v.preservesPitch && Math.abs(v.currentTime - 1) < 0.1', speed)
    page.locator(media).evaluate('v => v.play()')
    page.wait_for_function(f'() => document.querySelector("{media}").currentTime > 1.1')
    actual_rate = page.locator(media).evaluate('''async v => {
      const start = v.currentTime, wall = performance.now();
      await new Promise(resolve => setTimeout(resolve, 600));
      return (v.currentTime - start) / ((performance.now() - wall) / 1000);
    }''')
    assert 1.4 < actual_rate < 2.6, f'2x playback actually advanced at {actual_rate}'
    if media == 'video':
        assert page.evaluate('document.querySelector("video").videoWidth') == 160
        expect(page.locator('#subtitles')).to_be_enabled()
        page.wait_for_function('() => document.querySelector("video track")?.track.activeCues?.[0]?.text === "Проверка субтитров"')
        select_setting(page, '#subtitles', label='English')
        page.wait_for_function('() => document.querySelector("video track")?.track.activeCues?.[0]?.text === "Subtitle check"')
        select_setting(page, '#subtitles', value='')
        assert page.locator('video track').count() == 0
        select_setting(page, '#subtitles', label='English')
        page.evaluate('document.querySelector("#video-stage").requestFullscreen()')
        page.wait_for_function('() => document.fullscreenElement !== null')
        page.evaluate('document.exitFullscreen()')
    # Native media controls drive these same browser playback operations.
    page.evaluate(f'document.querySelector("{media}").pause()')
    expect(page.locator('#playback-status')).to_have_text('Пауза')
    page.evaluate(f'document.querySelector("{media}").currentTime = 3')
    page.wait_for_function(f'() => Math.abs(document.querySelector("{media}").currentTime - 3) < 0.2')
    page.locator('#next').click()
    expect(page.locator('#track-title')).to_have_text('Second track')
    if media == 'video':
        page.wait_for_function('() => document.querySelector("video").videoHeight === 160')
        expect(page.locator('#subtitles')).to_be_disabled()
        expect(page.locator('#subtitles')).to_contain_text('Нет доступных субтитров')
        assert page.locator('video track').count() == 0
    page.locator('#previous').click()
    expect(page.locator('#track-title')).to_have_text('Local track')
    assert page.locator(media).evaluate('v => v.playbackRate === 2')
    if media == 'video':
        page.wait_for_function('() => document.querySelector("video track")?.track.activeCues?.[0]?.text === "Subtitle check"')
        select_setting(page, '#subtitles', value='')
    page.wait_for_function(f'() => document.querySelector("{media}").readyState >= 2')
    page.evaluate(f'document.querySelector("{media}").currentTime = 7.7')
    expect(page.locator('#track-title')).to_have_text('Second track', timeout=10000)
    page.wait_for_function(f'() => document.querySelector("{media}").readyState >= 2')
    page.evaluate(f'document.querySelector("{media}").pause(); document.querySelector("{media}").currentTime = 2')
    page.wait_for_function(f'() => JSON.parse(localStorage.getItem("{storage_key}")).time >= 1.9')
    page.reload()
    expect(page.locator('#track-title')).to_have_text('Second track')
    page.wait_for_function(f'() => document.querySelector("{media}").currentTime >= 1.9')
    assert page.evaluate(f'document.querySelector("{media}").paused')
    expect(page.locator('#playback-speed')).to_have_value('2')
    assert page.locator(media).evaluate('v => v.playbackRate === 2')
    # Remote media goes through the actual origin request/upload relay.
    page.get_by_role('button', name='Remote album').click()
    expect(page.locator('#track-title')).to_have_text('Remote track')
    page.wait_for_function(f'() => !document.querySelector("{media}").paused && document.querySelector("{media}").currentTime > 0.1')
    page.wait_for_function(f'() => {{const v = document.querySelector("{media}"); return v.webkitAudioDecodedByteCount > 0 || v.mozHasAudio === true;}}')
    if media == 'video':
        expect(page.locator('#subtitles')).to_be_enabled()
        assert page.locator('video track').count() == 0  # Off survives reload and a new collection.
        select_setting(page, '#subtitles', label='English')
        page.wait_for_function('() => document.querySelector("video track")?.track.activeCues?.[0]?.text === "Remote subtitles"')
        page.route('**/subtitles/sidecar-*', lambda route: route.fulfill(status=503, body='offline'))
        select_setting(page, '#subtitles', label='Русские')
        expect(page.locator('#subtitle-retry')).to_be_visible()
        expect(page.locator(error_id)).to_be_hidden()
        page.unroute('**/subtitles/sidecar-*')
        page.locator('#subtitle-retry').click()
        page.wait_for_function('() => document.querySelector("video track")?.track.activeCues?.[0]?.text === "Удалённые субтитры"')
    page.evaluate(f'document.querySelector("{media}").currentTime = 5')
    page.wait_for_function(f'() => document.querySelector("{media}").currentTime >= 5')
    page.evaluate(f'document.querySelector("{media}").pause()')
    expect(page.locator(error_id)).to_be_hidden()
    page.screenshot(path=str(output / 'desktop.png'), full_page=True)
    page.locator('#show-tracks').click()
    expect(page.locator('#library-list button')).to_have_count(3)
    page.locator('#search').fill('Second')
    expect(page.locator('#library-list button')).to_have_count(1)
    page.locator('#library-list button').click()
    expect(page.locator('#track-title')).to_have_text('Second track')
    expect(page.locator('#queue-list button')).to_have_count(1)
    page.evaluate(f'document.querySelector("{media}").pause()')
    page.set_viewport_size({'width': 390, 'height': 844})
    assert page.evaluate('document.documentElement.scrollWidth <= innerWidth')
    if media == 'video':
        page.wait_for_function('''() => {
          const v = document.querySelector('video');
          return v.videoHeight === 160 && v.clientHeight > v.clientWidth &&
            v.clientHeight <= innerHeight * 0.65 + 1 && getComputedStyle(v).objectFit === 'contain';
        }''')
    page.screenshot(path=str(output / 'mobile.png'), full_page=True)
    # A failed stream and failed catalog refresh have visible, recoverable errors.
    page.route('**/api/media/*', lambda route: route.fulfill(status=503, body='offline'))
    page.locator('#queue-list button').click()
    # Firefox can retain a media resource across load(), even with HTTP cache disabled.
    page.evaluate(f'() => {{ const v = document.querySelector("{media}"); v.src += "?offline-test=1"; v.load(); v.play().catch(() => {{}}); }}')
    expect(page.locator(error_id)).to_be_visible()
    page.unroute('**/api/media/*')
    page.locator('#queue-list button').click()
    page.wait_for_function(f'() => !document.querySelector("{media}").paused && document.querySelector("{media}").currentTime > 0.1')
    expect(page.locator(error_id)).to_be_hidden()
    page.route('**/api/library', lambda route: route.fulfill(status=503, body='offline'))
    page.locator('#refresh').click()
    expect(page.locator(error_id)).to_contain_text('503')
    page.unroute('**/api/library')
    page.locator('#refresh').click()
    expect(page.locator(error_id)).to_be_hidden()
    assert page.evaluate('(key) => localStorage.getItem(key)', other_key) == 'other-player-state'
    assert not errors, errors
    browser.close()
print(f'PASS: local/origin playback, pause, seek, queue, auto-next, restore, search, errors, mobile. Screenshots: {output}')
