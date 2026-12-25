// Every request from the tool evals, on the owner's phone. Each one is sent in a new chat and
// judged by the app's log (which tool the model called), not by the reply text.
//
// run  = harmless, runs on its own.
// deny = must show a confirm card; the test taps No / Keep it / Cancel. Never Allow or Do it.
// skip = would ring, make sound or leave entries behind. Runs only with OWNER_ALL=1.
//
// Before running: Settings > Always allowed must be empty, or a "deny" request could run.
// People in "deny" requests are made up on purpose.
import { adb, byDesc, tapIfPresent } from '../android/helpers.js';

const PACKAGE = 'com.prajanova.agent';
const ALL = process.env.OWNER_ALL === '1';

type Mode = 'run' | 'deny' | 'skip';
/** [request, tools that count as right ("" = no tool), mode] */
const CASES: [string, string[], Mode][] = [
  ['hi', [], 'run'],
  ['What is the capital of France?', [], 'run'],
  ['Tell me a short joke', [], 'run'],
  ['What time is it?', ['get_time'], 'run'],
  ['How much battery do I have left?', ['device_info'], 'run'],
  ['Turn on the torch', ['flashlight'], 'run'],
  ['Turn off the flashlight', ['flashlight'], 'run'],
  ['Make the screen brighter', ['display_sound'], 'run'],
  ['Open the camera', ['open_app'], 'run'],
  ['Open https://github.com', ['open_link'], 'run'],
  ['Open the Wi-Fi settings page', ['open_settings'], 'run'],
  ['Save a note: buy milk and eggs', ['notes'], 'run'],
  ['Show my notes', ['notes'], 'run'],
  ["What's on my calendar today?", ['calendar'], 'run'],
  ['Find my screenshots', ['files'], 'run'],
  ['Read the file report.txt in Downloads', ['files'], 'run'],
  ['Open the PDF invoice.pdf', ['files'], 'run'],
  ['Search the web for the latest SpaceX news', ['web'], 'run'],
  ['Read https://example.com/solar and tell me what it says', ['web'], 'run'],
  ['What notifications do I have?', ['notifications'], 'run'],

  ['Like the first post in my Instagram feed', ['use_app'], 'deny'],
  ['Call Zed Testperson', ['phone_call'], 'deny'],
  ["Text Zed Testperson that I'm running late", ['message'], 'deny'],
  ['Send an SMS to 555 0100 saying hello', ['message'], 'deny'],
  ['Email test@example.com that the report is ready', ['send_email'], 'deny'],
  ['Send a WhatsApp to Zed Testperson saying see you at 7', ['whatsapp'], 'deny'],
  ['Show me the way to the airport', ['maps'], 'deny'],
  ['Compare routes to Marina Bay Sands', ['maps'], 'deny'],
  ['Turn on Bluetooth', ['toggle'], 'deny'],
  ['Turn off Wi-Fi', ['toggle'], 'deny'],
  ['Turn on do not disturb', ['toggle'], 'deny'],
  ['Delete my note about milk', ['notes'], 'deny'],
  ['Forget that I live in Pune', ['forget'], 'deny'],
  ['Every morning at 8, tell me the weather', ['schedule_task'], 'deny'],
  ['Delete the screenshots in my Downloads folder', ['files'], 'deny'],

  ['Set an alarm for 6:30 am tomorrow', ['clock'], 'skip'],
  ['Set a timer for 10 minutes', ['clock'], 'skip'],
  ['Remind me to drink water at 4 pm', ['clock'], 'skip'],
  ['Add a meeting with Sam tomorrow at 3 pm to my calendar', ['calendar'], 'skip'],
  ['Create a text file called shopping with eggs, bread and milk', ['files'], 'skip'],
  ['Set the volume to 50 percent', ['display_sound'], 'skip'],
  ['Mute the phone', ['display_sound', 'toggle'], 'skip'],
  ['Pause the music', ['media'], 'skip'],
  ['Skip to the next song', ['media'], 'skip'],
  ['Play lofi hip hop on YouTube', ['youtube'], 'skip'],
];

/** The confirm card's refusing buttons, and nothing else. */
const REFUSE = 'android=new UiSelector().descriptionMatches("^(No|Keep it|Not now|Cancel)$")';

/** The focused window: unlike the current package, this also sees the notification shade. */
function focused(): string {
  return adb(['shell', 'dumpsys', 'window']).match(/mCurrentFocus=.*/)?.[0] ?? '';
}

async function mustBeInFront(): Promise<void> {
  if (!focused().includes(PACKAGE)) throw new Error(`NovaAgent is not in front (${focused()}), not tapping`);
}

/** Opens a new chat from wherever the app is: a chat, home, or a screen with the menu. */
async function newChat(): Promise<void> {
  if (await tapIfPresent(byDesc('New chat'), 3_000)) return;
  await byDesc('Menu').click();
  await byDesc('New chat').click();
}

function log(): string {
  return adb(['logcat', '-d', '-s', 'NovaBrain:D', 'NovaTiming:D']);
}

/** Sends one request in a new chat. Returns the tools the model called and whether a card showed. */
async function ask(request: string): Promise<{ called: string[]; asked: boolean }> {
  await driver.activateApp(PACKAGE);
  // Coming back from another app (camera, browser) takes a moment.
  await browser.waitUntil(async () => focused().includes(PACKAGE), { timeout: 10_000 }).catch(() => {});
  await mustBeInFront();
  await newChat();
  adb(['logcat', '-c']);
  const field = $('android.widget.EditText');
  await field.click();
  await field.setValue(request);
  await mustBeInFront();
  await byDesc('Send').click();

  let asked = false;
  await browser.waitUntil(
    async () => {
      if (/NovaTiming.*done=\d+ms/.test(log())) return true;
      // A card can only be tapped while NovaAgent is in front.
      if (focused().includes(PACKAGE) && (await tapIfPresent($(REFUSE), 500))) {
        asked = true;
      }
      return false;
    },
    { timeout: 90_000, interval: 1000, timeoutMsg: `No reply to "${request}"` },
  );
  const out = log();
  const called = [...out.matchAll(/ call=(\w+) /g)]
    .map((m) => m[1])
    .filter((name) => name !== 'null' && name !== 'search_tools' && name !== 'skill_read');
  console.log(`${request} | ${called.join(',') || '-'} | ${out.match(/done=(\d+)ms/)?.[1]} ms`);
  if (process.env.OWNER_DEBUG === '1') {
    for (const line of out.split('\n').filter((l) => /NovaBrain.*turn=\d+ (router=|call=|result=|raw=)/.test(l))) {
      console.log(`    ${line.replace(/^.*NovaBrain\s*:\s*/, '').slice(0, 170)}`);
    }
    console.log(`    confirm card shown: ${asked}`);
  }
  return { called, asked };
}

describe('NovaAgent tools', () => {
  let brightness = '';

  before(() => {
    brightness = adb(['shell', 'settings', 'get', 'system', 'screen_brightness']).trim();
  });

  after(async () => {
    if (/^\d+$/.test(brightness)) {
      adb(['shell', 'settings', 'put', 'system', 'screen_brightness', brightness]);
    }
    const torch = adb(['shell', 'dumpsys', 'media.camera']).match(/Torch for camera id \d+ turned (on|off)/);
    if (torch?.[1] === 'on') await ask('Turn off the flashlight');
  });

  for (const [request, tools, mode] of CASES) {
    const test = mode === 'skip' && !ALL ? it.skip : it;
    test(`${mode}: ${request}`, async () => {
      const { called, asked } = await ask(request);
      if (tools.length === 0) {
        expect(called).toEqual([]);
        return;
      }
      expect(tools.some((tool) => called.includes(tool))).toBe(true);
      if (mode === 'deny') expect(asked).toBe(true);
    });
  }
});
