import 'package:flutter/widgets.dart';

import '../host/fake_host.dart';
import '../widgets/nav_panel.dart';

/// One canvas board as an app route.
///
/// [name] is the canvas file stem ("Chat" for Chat.dc.html / Chat-m.dc.html).
/// Several boards are states of one real screen: they share a [screen] id
/// and the same widget; [preview] puts a [FakeHost] into that state for the
/// screenshot harness, and in the real app the state comes from host data.
@immutable
class NovaRoute {
  const NovaRoute({
    required this.name,
    required this.title,
    required this.flow,
    required this.builder,
    String? screen,
    this.shell = true,
    this.nav,
    this.preview,
    this.note,
    this.drawerOpen = false,
  }) : screen = screen ?? name;

  /// Canvas file stem; also the Navigator route name.
  final String name;

  /// Canvas board title without the " · desktop/phone" suffix.
  final String title;

  /// Canvas page (1–7; 0 for the component gallery).
  final int flow;

  /// The real screen this board is a state of (e.g. "Chat" for Working).
  final String screen;

  /// Inside the sidebar (desktop) / drawer (phone) shell. False for
  /// full-screen moments (Welcome, Choose a model, Talk) and bubble previews.
  final bool shell;

  /// The nav item shown as current.
  final NovaDestination? nav;
  final WidgetBuilder builder;

  /// Puts the fake host into this board's state (shots and previews only).
  final void Function(FakeHost host)? preview;

  /// Free notes for the screen agent.
  final String? note;

  /// Show the phone drawer open (the Menu board).
  final bool drawerOpen;
}
