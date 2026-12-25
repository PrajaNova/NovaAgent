import { foregroundPackage } from '../android/helpers.js';

const APP_PKG = 'com.prajanova.agent';

const MESSAGES = [
  'hi',
  'turn on the torch',
  'turn off the torch',
  'turn on the torch',
  'turn off the torch',
  'how much battery is left',
  'turn on the torch and tell me the battery',
  'turn off the torch',
  'what time is it',
];

function byExactDesc(desc: string) {
  const escaped = desc.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
  return $(`android=new UiSelector().description("${escaped}")`);
}

function composerField() {
  return $('android=new UiSelector().className("android.widget.EditText")');
}

function stopButton() {
  return byExactDesc('Stop');
}

function sendButton() {
  return byExactDesc('Send');
}

function confirmCard() {
  return byExactDesc('Confirm card');
}

function assertNovaInFront(action: string): void {
  const pkg = foregroundPackage();
  if (pkg !== APP_PKG) {
    throw new Error(`Stopping before ${action}: expected ${APP_PKG} in front, got ${pkg || '(unknown)'}`);
  }
}

async function safeClick(el: ReturnType<typeof $>, label: string): Promise<void> {
  assertNovaInFront(`tapping "${label}"`);
  await el.click();
}

async function safeSetValue(el: ReturnType<typeof $>, value: string, label: string): Promise<void> {
  assertNovaInFront(`typing into "${label}"`);
  await el.setValue(value);
}

function decodeXml(s: string): string {
  return s
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

function extractLabels(xml: string): string[] {
  const labels: string[] = [];
  const re = /content-desc="([^"]*)"[^>]*text="([^"]*)"|text="([^"]*)"[^>]*content-desc="([^"]*)"/g;
  for (const m of xml.matchAll(re)) {
    const desc = decodeXml(m[1] ?? m[4] ?? '').trim();
    const text = decodeXml(m[2] ?? m[3] ?? '').trim();
    const val = desc || text;
    if (val) labels.push(val);
  }
  return labels;
}

const CHROME_LABELS = new Set([
  'Reply to NovaAgent',
  'Ask NovaAgent',
  'Add a file',
  'Dictate',
  'Talk',
  'Send',
  'Stop',
  'Tools',
  'Menu',
  'New chat',
  'Model for this chat',
  'Rename chat',
  'Delete chat',
  'Working…',
  'Runs on this device. Nothing leaves it.',
]);

function replyAfterMessage(xml: string, sentText: string): { reply: string; tools: string[]; stats: string } {
  const labels = extractLabels(xml);
  let lastIdx = -1;
  for (let i = 0; i < labels.length; i++) {
    if (labels[i] === sentText) lastIdx = i;
  }
  if (lastIdx === -1) {
    return { reply: '(reply not found in tree)', tools: [], stats: '' };
  }
  const tools: string[] = [];
  const body: string[] = [];
  let stats = '';
  for (let i = lastIdx + 1; i < labels.length; i++) {
    const label = labels[i];
    if (CHROME_LABELS.has(label)) break;
    if (label.startsWith('Reply stats:')) {
      stats = label.replace(/^Reply stats:\s*/, '');
      continue;
    }
    if (label.startsWith('Done: ')) {
      tools.push(label.replace(/^Done:\s*/, ''));
      continue;
    }
    body.push(label);
  }
  return { reply: body.join(' ').trim(), tools, stats };
}

async function startNewChat(): Promise<void> {
  assertNovaInFront('starting a new chat');
  const directNew = byExactDesc('New chat');
  if (await directNew.isDisplayed().catch(() => false)) {
    await safeClick(directNew, 'New chat');
    return;
  }
  const menu = byExactDesc('Menu');
  if (await menu.waitForDisplayed({ timeout: 5_000 }).catch(() => false)) {
    await safeClick(menu, 'Menu');
    const drawerNew = byExactDesc('New chat');
    await drawerNew.waitForDisplayed({ timeout: 5_000 });
    await safeClick(drawerNew, 'New chat');
  }
}

async function sendAndWait(message: string, timeoutMs = 120_000): Promise<{ reply: string; tools: string[]; stats: string; seconds: number }> {
  const field = composerField();
  await field.waitForDisplayed({ timeout: 15_000 });
  const beforeXml = await browser.getPageSource();
  const beforeStatsCount = (beforeXml.match(/Reply stats:/g) ?? []).length;

  await safeClick(field, 'composer');
  await safeSetValue(field, message, 'composer');

  const send = sendButton();
  await send.waitForDisplayed({ timeout: 5_000 });
  const started = Date.now();
  await safeClick(send, 'Send');

  // Wait until the turn starts and finishes, without ever tapping Allow/Always/Do it.
  const deadline = started + timeoutMs;
  let sawWorking = false;
  while (Date.now() < deadline) {
    assertNovaInFront(`waiting for reply to "${message}"`);
    if (await confirmCard().isDisplayed().catch(() => false)) {
      throw new Error(`Unexpected confirm card for "${message}"; refusing to tap Allow/Always/Do it.`);
    }
    const working = await stopButton().isDisplayed().catch(() => false);
    if (working) {
      sawWorking = true;
    } else {
      const xml = await browser.getPageSource();
      const statsCount = (xml.match(/Reply stats:/g) ?? []).length;
      const composerReady = await composerField().isDisplayed().catch(() => false);
      const elapsed = Date.now() - started;
      if (composerReady && (sawWorking || statsCount > beforeStatsCount || elapsed > 10_000)) {
        const seconds = (Date.now() - started) / 1000;
        return { ...replyAfterMessage(xml, message), seconds };
      }
    }
    await browser.pause(500);
  }
  throw new Error(`Timed out after ${timeoutMs}ms waiting for reply to "${message}"`);
}

describe('Owner phone router conversation check', () => {
  let torchMayBeOn = false;

  after(async () => {
    if (!torchMayBeOn) return;
    if (foregroundPackage() !== APP_PKG) {
      console.warn('WARN: torch may still be on, and NovaAgent is not in front — please turn the torch off manually.');
      return;
    }
    try {
      const res = await sendAndWait('turn off the torch', 60_000);
      torchMayBeOn = false;
      console.log(`[cleanup] turn off the torch -> ${res.seconds.toFixed(1)}s | tools=${JSON.stringify(res.tools)} | reply=${JSON.stringify(res.reply)}`);
    } catch (err) {
      console.warn(`WARN: failed to turn off the torch during cleanup: ${String(err)}`);
    }
  });

  it('sends the scripted conversation in order and prints replies and timings', async () => {
    assertNovaInFront('starting test');
    await startNewChat();

    for (let i = 0; i < MESSAGES.length; i++) {
      const msg = MESSAGES[i];
      if (msg.includes('turn on the torch')) {
        torchMayBeOn = true;
      }
      const res = await sendAndWait(msg);
      if (msg === 'turn off the torch') {
        torchMayBeOn = false;
      }
      const toolsPart = res.tools.length ? ` | tools=${JSON.stringify(res.tools)}` : '';
      const statsPart = res.stats ? ` | stats=${res.stats}` : '';
      console.log(`[${i + 1}/${MESSAGES.length}] "${msg}" -> ${res.seconds.toFixed(1)}s${toolsPart}${statsPart} | reply=${JSON.stringify(res.reply)}`);
    }
  });
});
