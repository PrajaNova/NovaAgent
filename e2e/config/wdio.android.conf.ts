import { execFileSync } from 'node:child_process';
import path from 'node:path';
import { sharedConfig } from './wdio.shared.conf.js';

const rootDir = path.resolve(import.meta.dirname, '..');
process.env.APPIUM_HOME ??= path.join(rootDir, 'node_modules', '.appium');

export const config: WebdriverIO.Config = {
  ...sharedConfig,
  // Smoke first: it is the spec that checks onboarding on the freshly cleared app.
  specs: [path.join(rootDir, 'specs/android/smoke.spec.ts'), path.join(rootDir, 'specs/android/**/*.spec.ts')],
  maxInstances: 1,
  services: ['appium'],
  capabilities: [
    {
      platformName: 'Android',
      'appium:automationName': 'UiAutomator2',
      'appium:appPackage': 'com.prajanova.agent',
      'appium:appActivity': '.app.MainActivity',
      'appium:noReset': true,
      'appium:forceAppLaunch': true,
      'appium:shouldTerminateApp': true,
      'appium:autoGrantPermissions': false,
      // Keep NovaAgent's accessibility service on: UiAutomator2 suppresses other services by default.
      'appium:disableSuppressAccessibilityService': true,
    },
  ],
  onPrepare() {
    execFileSync('bash', [path.join(rootDir, 'scripts/prepare-android.sh')], {
      stdio: 'inherit',
    });
  },
};
