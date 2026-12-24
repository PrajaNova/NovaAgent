import '../screens/flow1/routes.dart';
import '../screens/flow2/routes.dart';
import '../screens/flow3/routes.dart';
import '../screens/flow4/routes.dart';
import '../screens/flow5/routes.dart';
import '../screens/flow6/routes.dart';
import '../screens/flow7/routes.dart';
import '../screens/gallery/routes.dart';
import 'route.dart';

/// The route registry. Each flow owns its own file
/// (lib/src/screens/flowN/routes.dart) and lists its boards there; this file
/// only joins them, so screen agents never edit the same file.
///
/// Real screens and their canvas states (one widget per real screen; the
/// state comes from host data, or from `NovaRoute.preview` in shots):
/// - Main: Home (flow 1). Menu (flow 6) is Main with the phone drawer open.
/// - Chat: Chat, Working, FileAttached, FileMade, Missed, DeleteConfirm
///   (dialog over Chat), PlusMenu and ModelPicker (sheets over Chat) — flow 2.
/// - Talk: Talk, TalkSpeaking, MicDenied — flow 3.
/// - Bubble previews: BubbleIdle, BubbleListening, BubbleWorking, Bubble,
///   BubbleResult — previews only; the real bubble is native Compose.
/// - Screen control: ScreenControlOn, TaskRunning, HandBack — flow 4.
/// - Memory: Memory, MemoryEmpty (and AddMemory as its sheet/screen) — flow 6.
/// - Onboarding: Welcome, ChooseModel, LowMemory, Download, VoiceSetup — flow 1.
abstract final class NovaRoutes {
  static List<NovaRoute>? _all;

  /// Every route, in canvas order.
  static List<NovaRoute> get all => _all ??= [
        ...flow1Routes(),
        ...flow2Routes(),
        ...flow3Routes(),
        ...flow4Routes(),
        ...flow5Routes(),
        ...flow6Routes(),
        ...flow7Routes(),
        ...galleryRoutes(),
      ];

  static final Map<String, NovaRoute> _byName = {for (final r in all) r.name: r};

  static NovaRoute? byName(String name) => _byName[name];

  static Iterable<String> get names => _byName.keys;

  /// Route names used across flows.
  static const main = 'Main';
  static const chat = 'Chat';
  static const welcome = 'Welcome';
  static const talk = 'Talk';
  static const scheduled = 'Scheduled';
  static const memory = 'Memory';
  static const activity = 'Activity';
  static const settings = 'Settings';
  static const searchChats = 'SearchChats';
  static const modelSettings = 'ModelSettings';
  static const gallery = 'Gallery';
}
