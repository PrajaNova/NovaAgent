import { allowPermissionIfAsked, byExactText, byText, ensureOnboarded, openMarketplace } from './helpers.js';

describe('Model download', () => {
  before(ensureOnboarded);

  // Cancel right away: on fast Wi-Fi Qwen3 1.7B (977 MB) finishes in under 30 s.
  it('starts a Qwen3 1.7B download and cancels it', async () => {
    await openMarketplace();
    await byText('Qwen3 1.7B').waitForDisplayed({ timeout: 10_000 });

    // Gemma is pushed by prepare (shows Delete), so the first Download is Qwen3 1.7B.
    await byExactText('Download').click();
    await allowPermissionIfAsked();

    const cancel = byExactText('Cancel');
    await cancel.waitForDisplayed({ timeout: 10_000 });
    await cancel.click();

    await expect(byExactText('Download')).toBeDisplayed({ wait: 15_000 });
  });
});
