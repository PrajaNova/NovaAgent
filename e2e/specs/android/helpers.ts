import type { ChainablePromiseElement } from 'webdriverio';

function escapeSelector(value: string): string {
  return value.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
}

export function byText(text: string): ChainablePromiseElement {
  return $(`android=new UiSelector().textContains("${escapeSelector(text)}")`);
}

export function byDesc(desc: string): ChainablePromiseElement {
  return $(`android=new UiSelector().descriptionContains("${escapeSelector(desc)}")`);
}

export async function tapIfPresent(
  el: ChainablePromiseElement,
  timeoutMs = 3000,
): Promise<boolean> {
  const visible = await el.waitForDisplayed({ timeout: timeoutMs }).catch(() => false);
  if (!visible) return false;
  await el.click();
  return true;
}

/** Taps Allow on Android permission prompts (the app asks several in a row at start). Never used for in-app confirms. */
export async function allowPermissionIfAsked(): Promise<void> {
  const allowBtn = () =>
    $('android=new UiSelector().resourceIdMatches(".*permissioncontroller:id/permission_allow(_foreground_only)?_button")');
  for (let i = 0; i < 5 && (await tapIfPresent(allowBtn(), 2000)); i++);
}

/** Exact text match, for buttons whose label is also part of other text ("Download" vs "Downloaded"). */
export function byExactText(text: string): ChainablePromiseElement {
  return $(`android=new UiSelector().text("${escapeSelector(text)}")`);
}

/** From the home screen: Account and settings → Marketplace. Each spec file gets a fresh session. */
export async function openMarketplace(): Promise<void> {
  await byDesc('Account and settings').click();
  const marketplace = byText('Marketplace');
  await marketplace.waitForDisplayed({ timeout: 10_000 });
  await marketplace.click();
}

/** Goes through onboarding if it shows, then waits for the chat home. Call in each spec's `before`: spec files run in any order. */
export async function ensureOnboarded(): Promise<void> {
  await allowPermissionIfAsked();
  if (await tapIfPresent(byText('Get started'), 8_000)) {
    await allowPermissionIfAsked();
    await byText('Start chatting').waitForDisplayed({ timeout: 10_000 });
    await byText('Start chatting').click();
    await allowPermissionIfAsked();
  }
  await tapIfPresent(byText('Not now'), 3_000);
  await byText('Ask NovaAgent').waitForDisplayed({ timeout: 30_000 });
}
