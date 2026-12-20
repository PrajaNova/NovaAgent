import {
  adb,
  dismissBubbleCardIfAny,
  ensureOnboarded,
  foregroundPackage,
  mediaState,
  say,
} from './helpers.js';

const YT_PKG = 'com.google.android.youtube';

async function sayOrFail(command: string): Promise<void> {
  const line = await say(command);
  console.log(line);
  if (/look=Approval\b/i.test(line) || /tap the tick/i.test(line)) {
    await dismissBubbleCardIfAny();
    throw new Error(`Unexpected confirm card for "${command}": ${line}`);
  }
}

describe('YouTube via voice bubble', () => {
  let previousTitle: string | null = null;

  before(ensureOnboarded);

  after(async () => {
    await dismissBubbleCardIfAny();
    adb(['shell', 'am', 'force-stop', YT_PKG]);
  });

  it('opens YouTube', async () => {
    await sayOrFail('open YouTube');
    await browser.waitUntil(async () => foregroundPackage() === YT_PKG, {
      timeout: 30_000,
      interval: 1000,
      timeoutMsg: 'Expected YouTube to be in the foreground',
    });
  });

  it('searches for lofi beats', async () => {
    await sayOrFail('search lofi beats on YouTube');
    await browser.waitUntil(
      async () =>
        foregroundPackage() === YT_PKG &&
        (await driver.getPageSource()).toLowerCase().includes('lofi'),
      {
        timeout: 30_000,
        interval: 1000,
        timeoutMsg: 'Expected YouTube search results for lofi',
      },
    );
  });

  it('plays the first video', async () => {
    await sayOrFail('play the first video');
    await browser.waitUntil(async () => (await mediaState(YT_PKG)).state === 'PLAYING', {
      timeout: 30_000,
      interval: 1000,
      timeoutMsg: 'Expected YouTube media state to be PLAYING',
    });
    previousTitle = (await mediaState(YT_PKG)).title;
  });

  it('pauses playback', async () => {
    await sayOrFail('pause');
    await browser.waitUntil(async () => (await mediaState(YT_PKG)).state === 'PAUSED', {
      timeout: 30_000,
      interval: 1000,
      timeoutMsg: 'Expected YouTube media state to be PAUSED',
    });
  });

  it('changes to the next song', async () => {
    await sayOrFail('next song');
    await browser.waitUntil(
      async () => {
        const cur = await mediaState(YT_PKG);
        return cur.state === 'PLAYING' && cur.title !== null && cur.title !== previousTitle;
      },
      {
        timeout: 30_000,
        interval: 1000,
        timeoutMsg: `Expected YouTube to play a different title from "${previousTitle}"`,
      },
    );
  });

  it('closes YouTube', async () => {
    await sayOrFail('close YouTube');
    await browser.waitUntil(async () => foregroundPackage() !== YT_PKG, {
      timeout: 30_000,
      interval: 1000,
      timeoutMsg: 'Expected YouTube to no longer be in the foreground',
    });
  });
});
