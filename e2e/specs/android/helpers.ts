import { execFileSync } from 'node:child_process';
import type { ChainablePromiseElement } from 'webdriverio';

export function adb(args: string[]): string {
  const serial = process.env.ANDROID_SERIAL;
  return execFileSync('adb', serial ? ['-s', serial, ...args] : args, { encoding: 'utf8' });
}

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

/** Sends a voice-bubble command via debug BubbleSayReceiver and returns its NovaSay logcat line. */
export async function say(command: string, timeoutMs = 90_000): Promise<string> {
  adb(['logcat', '-c']);
  const quoted = `'${command.replace(/'/g, "'\\''")}'`;
  adb(['shell', `am broadcast -n com.prajanova.agent/.BubbleSayReceiver --es say ${quoted}`]);

  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const out = adb(['logcat', '-d', '-s', 'NovaSay:I']);
    const line = out.split(/\r?\n/).find((l) => l.includes(`"${command}"`));
    if (line) return line;
    await new Promise((r) => setTimeout(r, 1000));
  }
  throw new Error(`Timed out after ${timeoutMs}ms waiting for NovaSay reply to "${command}"`);
}

export async function mediaState(pkg: string): Promise<{ state: string; title: string | null }> {
  const out = adb(['shell', 'dumpsys', 'media_session']);
  const lines = out.split(/\r?\n/);
  const start = lines.findIndex((l) => l.trim() === `package=${pkg}`);
  if (start === -1) return { state: 'NONE', title: null };

  let state = 'NONE';
  let title: string | null = null;
  for (let i = start + 1; i < lines.length; i++) {
    const line = lines[i];
    if (line.trim().startsWith('package=')) break;
    const stateMatch = line.match(/state=PlaybackState\s*\{state=([A-Z_]+)\(/);
    if (stateMatch) state = stateMatch[1];
    const titleMatch = line.match(/metadata:.*description=([^,\r\n]+)/);
    if (titleMatch) {
      const t = titleMatch[1].trim();
      title = t && t !== 'null' ? t : null;
    }
  }
  return { state, title };
}

export function foregroundPackage(): string {
  const out = adb(['shell', 'dumpsys', 'activity', 'activities']);
  const m = out.match(/topResumedActivity=ActivityRecord\{[^\s]+\s+u\d+\s+([^\s/]+)\//);
  return m ? m[1] : '';
}

/** Dismisses the bubble confirm card via its Cancel (cross) button only; never taps Approve. */
export async function dismissBubbleCardIfAny(): Promise<void> {
  const capsule = $('android=new UiSelector().description("Confirm action")');
  if (await capsule.waitForDisplayed({ timeout: 1000 }).catch(() => false)) {
    await tapIfPresent($('android=new UiSelector().description("Cancel")'), 2000);
  }
}
