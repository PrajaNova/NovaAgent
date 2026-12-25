import path from 'node:path';
import { sharedConfig } from './wdio.shared.conf.js';

const rootDir = path.resolve(import.meta.dirname, '..');
process.env.APPIUM_HOME ??= path.join(rootDir, 'node_modules', '.appium');

// Owner-phone config: attaches to the already-installed NovaAgent without running
// prepare-android.sh, installing an APK, force-stopping, resetting, or clearing any data.
export const config: WebdriverIO.Config = {
  ...sharedConfig,
  specs: [path.join(rootDir, 'specs/owner/**/*.spec.ts')],
  maxInstances: 1,
  services: ['appium'],
  mochaOpts: {
    ...sharedConfig.mochaOpts,
    timeout: 600_000,
  },
  capabilities: [
    {
      platformName: 'Android',
      'appium:automationName': 'UiAutomator2',
      'appium:appPackage': 'com.prajanova.agent',
      'appium:appActivity': '.app.MainActivity',
      'appium:noReset': true,
      'appium:fullReset': false,
      'appium:dontStopAppOnReset': true,
      'appium:forceAppLaunch': false,
      'appium:shouldTerminateApp': false,
      'appium:autoGrantPermissions': false,
      // Keep NovaAgent's accessibility service on: UiAutomator2 suppresses other services by default.
      'appium:disableSuppressAccessibilityService': true,
    },
  ],
};
