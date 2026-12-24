import 'dart:async';

import 'package:material_ui/material_ui.dart';

import '../host/nova_host.dart';
import '../host/scope.dart';
import '../screens/flow4/screen_control_screen.dart' show showScreenControlPromptIfNeeded;
import '../theme/theme.dart';
import '../widgets/surfaces.dart';
import 'route.dart';
import 'routes.dart';
import 'shell.dart';

/// A clock screens read, so previews and shots can fix the time.
abstract final class NovaClock {
  static DateTime? fixed;
  static DateTime now() => fixed ?? DateTime.now();
}

/// The whole UI. Give it a [NovaHost]: `ChannelNovaHost()` on a device,
/// `FakeHost()` for previews.
class NovaApp extends StatefulWidget {
  const NovaApp({super.key, required this.host, this.initialRoute, this.navigatorObservers = const []});

  final NovaHost host;

  /// Watches navigation (tests).
  final List<NavigatorObserver> navigatorObservers;

  /// A route name from [NovaRoutes]. Null: Welcome until onboarding is done,
  /// then Main (asks `app.bootstrap`).
  final String? initialRoute;

  @override
  State<NovaApp> createState() => _NovaAppState();
}

class _NovaAppState extends State<NovaApp> {
  final _navigator = GlobalKey<NavigatorState>();
  StreamSubscription<void>? _openModels;

  @override
  void initState() {
    super.initState();
    _openModels = widget.host.navOpenModels.listen(
      (_) => _navigator.currentState?.pushNamed(NovaRoutes.modelSettings),
      onError: (Object _) {},
    );
  }

  @override
  void dispose() {
    _openModels?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => NovaHostScope(
        host: widget.host,
        child: MaterialApp(
          title: 'NovaAgent',
          debugShowCheckedModeBanner: false,
          theme: novaTheme(),
          navigatorKey: _navigator,
          navigatorObservers: widget.navigatorObservers,
          initialRoute: widget.initialRoute ?? '/',
          onGenerateRoute: (settings) {
            final name = settings.name ?? '/';
            if (name == '/') {
              return PageRouteBuilder<void>(settings: settings, pageBuilder: (_, _, _) => const _Boot());
            }
            final route = NovaRoutes.byName(name) ?? NovaRoutes.byName(NovaRoutes.main)!;
            return novaPageRoute(route, settings);
          },
        ),
      );
}

/// The page for a [NovaRoute]: the Morning Ground, the shell when the route
/// has one, and a 200 ms fade ([animate] false: none, the page is there at
/// full strength on its first frame).
PageRoute<T> novaPageRoute<T>(NovaRoute route, [RouteSettings? settings, bool animate = true]) => PageRouteBuilder<T>(
      settings: settings ?? RouteSettings(name: route.name),
      transitionDuration: animate ? const Duration(milliseconds: 200) : Duration.zero,
      reverseTransitionDuration: const Duration(milliseconds: 150),
      pageBuilder: (context, _, _) => NovaRoutePage(route: route),
      transitionsBuilder: (context, anim, _, child) => FadeTransition(
        opacity: CurvedAnimation(parent: anim, curve: Curves.easeOut),
        child: child,
      ),
    );

/// Builds one route on the ground, inside the shell when it has one.
class NovaRoutePage extends StatelessWidget {
  const NovaRoutePage({super.key, required this.route});
  final NovaRoute route;

  @override
  Widget build(BuildContext context) {
    final body = Builder(builder: route.builder);
    return Material(
      type: MaterialType.transparency,
      child: MorningGround(
        // The ground stays full-screen; the page sits above the keyboard.
        child: NovaKeyboardLift(
          child: route.shell
              ? NovaShell(
                  current: route.nav,
                  drawerOpen: route.drawerOpen,
                  highlightChat: route.screen == NovaRoutes.chat,
                  child: body,
                )
              : body,
        ),
      ),
    );
  }
}

class _Boot extends StatefulWidget {
  const _Boot();
  @override
  State<_Boot> createState() => _BootState();
}

class _BootState extends State<_Boot> {
  bool _started = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    final host = NovaHostScope.of(context);
    host.appBootstrap().then((b) {
      if (!mounted) return;
      final nav = Navigator.of(context);
      nav.pushReplacementNamed(b.onboardingDone ? NovaRoutes.main : NovaRoutes.welcome);
      // Once per start, on Main: the screen control prompt when the startup
      // check asks for it. iOS and macOS have no screen control.
      if (b.onboardingDone && b.platform != 'ios' && b.platform != 'macos') {
        showScreenControlPromptIfNeeded(nav.context, startup: true);
      }
    }, onError: (Object _) {
      if (mounted) Navigator.of(context).pushReplacementNamed(NovaRoutes.main);
    });
  }

  @override
  Widget build(BuildContext context) => const MorningGround();
}
