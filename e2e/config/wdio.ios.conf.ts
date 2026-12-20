import path from 'node:path';
import { sharedConfig } from './wdio.shared.conf.js';

// iOS e2e is not set up yet.
const rootDir = path.resolve(import.meta.dirname, '..');

export const config: WebdriverIO.Config = {
  ...sharedConfig,
  specs: [path.join(rootDir, 'specs/ios/**/*.spec.ts')],
  capabilities: [
    {
      platformName: 'iOS',
      'appium:automationName': 'XCUITest',
    },
  ],
};
