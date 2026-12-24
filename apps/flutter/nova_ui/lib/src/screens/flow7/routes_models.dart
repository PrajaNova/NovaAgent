// Flow 7 · Models: Models (with search) -> Model details; Add a model by
// link; Hosted model. Owned by the flow 7 models agent; joined into
// flow7Routes() in routes.dart.
import '../../app/route.dart';
import '../../host/fake_host.dart';
import '../../host/models.dart';
import '../../widgets/nav_panel.dart';
import 'models/add_model_link_screen.dart';
import 'models/hosted_model_screen.dart';
import 'models/model_detail_screen.dart';
import 'models/model_format.dart';
import 'models/model_settings_screen.dart';

/// The canvas list: LFM3 1.7B (in use) and Qwen3.5 2B on the device,
/// Qwen3.5 4B ready to download.
void previewCanvasModels(FakeHost h) {
  JsonMap model(String id, String name, int size, double ram, String summary) => {
    'id': id,
    'name': name,
    'url': 'https://example.invalid/$id.gguf',
    'sizeBytes': size,
    'builtIn': true,
    'minTotalRamGb': ram,
    'maxContextTokens': 32768,
    'summary': 'Example: $summary',
    'tools': true,
  };
  h.setModelRows([
    FakeHost.exampleModelRow(
      model(kDefaultModelId, 'LFM3 1.7B', 1073741824, 4, 'the default.'),
      {'state': 'Ready'},
      active: true,
      downloaded: 1073741824,
    ),
    FakeHost.exampleModelRow(model('qwen3_5_2b', 'Qwen3.5 2B', 1288490189, 4, 'careful answers.'), {
      'state': 'Ready',
    }, downloaded: 1288490189),
    FakeHost.exampleModelRow(model('qwen3_5_4b', 'Qwen3.5 4B', 2791728742, 8, 'needs 8 GB of memory.'), {
      'state': 'NotDownloaded',
    }, maybeTooBig: true),
  ]);
}

List<NovaRoute> flow7ModelRoutes() => [
  NovaRoute(
    name: ModelRoutes.list,
    title: 'Models (search)',
    flow: 7,
    nav: NovaDestination.settings,
    preview: previewCanvasModels,
    builder: (_) => const ModelSettingsScreen(),
  ),
  NovaRoute(
    name: ModelRoutes.detail,
    title: 'Model details',
    flow: 7,
    nav: NovaDestination.settings,
    preview: previewCanvasModels,
    builder: (_) => const ModelDetailScreen(),
  ),
  NovaRoute(
    name: ModelRoutes.addLink,
    title: 'Add a model by link',
    flow: 7,
    nav: NovaDestination.settings,
    builder: (_) => const AddModelLinkScreen(),
  ),
  NovaRoute(
    name: ModelRoutes.hosted,
    title: 'Hosted model',
    flow: 7,
    nav: NovaDestination.settings,
    preview: (h) {
      h.setHosted({'url': kClaudeUrl, 'model': kClaudeModel, 'hasKey': true});
      h.setSettingRaw(kHostedTypedChatsKey, true);
    },
    builder: (_) => const HostedModelScreen(),
  ),
];
