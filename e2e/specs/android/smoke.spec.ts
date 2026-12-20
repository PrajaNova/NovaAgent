import { allowPermissionIfAsked, byText, openMarketplace, tapIfPresent } from './helpers.js';

describe('NovaAgent smoke', () => {
  it('opens NovaAgent', async () => {
    await allowPermissionIfAsked();
    await browser.waitUntil(
      async () => (await driver.getCurrentPackage()) === 'com.prajanova.agent',
      { timeout: 15_000, timeoutMsg: 'Expected NovaAgent to be in the foreground' },
    );
    expect(await driver.getCurrentPackage()).toBe('com.prajanova.agent');
  });

  it('gets through onboarding', async () => {
    const getStarted = byText('Get started');
    await getStarted.waitForDisplayed({ timeout: 15_000 });
    await getStarted.click();
    await allowPermissionIfAsked();

    await byText('Choose your first model').waitForDisplayed({ timeout: 10_000 });
    await expect(byText('Gemma 4 E2B')).toBeDisplayed();
    await expect(byText('Downloaded')).toBeDisplayed();

    const startChatting = byText('Start chatting');
    await startChatting.waitForDisplayed({ timeout: 10_000 });
    await startChatting.click();
    await allowPermissionIfAsked();

    // Dismiss the optional screen-control prompt if shown after onboarding.
    await tapIfPresent(byText('Not now'), 3_000);

    await byText('Ask NovaAgent').waitForDisplayed({ timeout: 30_000 });
  });

  it('shows Gemma 4 E2B as ready', async () => {
    await openMarketplace();

    await byText('Gemma 4 E2B').waitForDisplayed({ timeout: 10_000 });
    await expect(byText('Gemma 4 E2B')).toBeDisplayed();
    await expect(byText('Delete')).toBeDisplayed();
  });
});
