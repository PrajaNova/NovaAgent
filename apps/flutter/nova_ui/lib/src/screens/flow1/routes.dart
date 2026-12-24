// Flow 1 · First run: Welcome -> Choose a model -> (Not enough memory) -> Downloading -> Voice setup -> Home
//
// The app opens Welcome while `app.bootstrap` says onboardingDone is false
// (NovaApp's boot route). Boards that are states of one real screen share
// `screen` and the same widget, with `preview` putting the FakeHost into
// that state.
import 'package:flutter/widgets.dart';

import '../../app/route.dart';
import '../../host/fake_host.dart';
import '../../host/models.dart';
import 'choose_model_screen.dart';
import 'download_screen.dart';
import 'first_run.dart';
import 'home_screen.dart';
import 'voice_setup_screen.dart';
import 'welcome_screen.dart';

const _gib = 1024 * 1024 * 1024;

/// Example built-in models as the canvas shows them (sizes and notes).
List<JsonMap> _exampleModels(FakeHost h, {bool lfmDownloading = false}) => [
      FakeHost.exampleModelRow(
        {'id': 'lfm3_1_7b', 'name': 'LFM3 1.7B', 'url': 'https://example.invalid/lfm3-1.7b-q4_0.gguf', 'sizeBytes': _gib, 'builtIn': true, 'minTotalRamGb': 4.0, 'summary': 'The default. Quick and good with tools.'},
        lfmDownloading ? {'state': 'Downloading', 'percent': 39} : {'state': 'NotDownloaded'},
        active: true,
        downloaded: lfmDownloading ? 432013312 : 0,
      ),
      FakeHost.exampleModelRow(
        {'id': 'qwen3_5_2b', 'name': 'Qwen3.5 2B', 'url': 'https://example.invalid/qwen3.5-2b-q4_0.gguf', 'sizeBytes': (1.2 * _gib).round(), 'builtIn': true, 'minTotalRamGb': 4.0, 'summary': 'Another small, quick option.'},
        {'state': 'NotDownloaded'},
      ),
      FakeHost.exampleModelRow(
        {'id': 'qwen3_5_4b', 'name': 'Qwen3.5 4B', 'url': 'https://example.invalid/qwen3.5-4b-q4_0.gguf', 'sizeBytes': (2.6 * _gib).round(), 'builtIn': true, 'minTotalRamGb': 8.0, 'summary': 'Bigger and slower. Needs more memory.'},
        {'state': 'NotDownloaded'},
      ),
    ];

void _firstRun(FakeHost h, {bool lfmDownloading = false}) {
  h.startFirstRun();
  h.setModelRows(_exampleModels(h, lfmDownloading: lfmDownloading));
  h.setVoicePack({'state': 'Missing'});
}

List<NovaRoute> flow1Routes() => [
      NovaRoute(
        name: FirstRunRoutes.welcome,
        title: 'Welcome',
        flow: 1,
        shell: false,
        preview: _firstRun,
        builder: (_) => const WelcomeScreen(),
      ),
      NovaRoute(
        name: FirstRunRoutes.chooseModel,
        title: 'Choose a model',
        flow: 1,
        shell: false,
        preview: _firstRun,
        builder: (_) => const ChooseModelScreen(),
      ),
      NovaRoute(
        name: FirstRunRoutes.lowMemory,
        title: 'Not enough memory',
        flow: 1,
        screen: FirstRunRoutes.chooseModel,
        shell: false,
        preview: (h) {
          _firstRun(h);
          h.memoryCheckResult = {'fits': false, 'needBytes': (3.6 * _gib).round(), 'freeBytes': (2.4 * _gib).round(), 'likelyTooBig': true, 'belowMinRam': false};
        },
        builder: (_) => const ChooseModelScreen(checkOnOpen: 'qwen3_5_4b'),
      ),
      NovaRoute(
        name: FirstRunRoutes.download,
        title: 'Downloading',
        flow: 1,
        shell: false,
        preview: (h) => _firstRun(h, lfmDownloading: true),
        builder: (context) {
          final id = ModalRoute.of(context)?.settings.arguments;
          return DownloadScreen(modelId: id is String ? id : null);
        },
      ),
      NovaRoute(
        name: FirstRunRoutes.voiceSetup,
        title: 'Voice setup',
        flow: 1,
        shell: false,
        preview: (h) {
          _firstRun(h);
          h.setVoiceModel(VoiceModelIds.asr, {'id': VoiceModelIds.asr, 'state': 'Missing', 'total': 62914560});
          h.setVoiceModel(VoiceModelIds.tts, {'id': VoiceModelIds.tts, 'state': 'Missing', 'total': 94371840});
        },
        builder: (_) => const VoiceSetupScreen(),
      ),
      NovaRoute(
        name: 'Main',
        title: 'Home',
        flow: 1,
        builder: (_) => const HomeScreen(),
      ),
    ];
