import 'package:flutter/widgets.dart';

import '../host/models.dart';
import '../host/scope.dart';
import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import '../widgets/buttons.dart';
import '../widgets/nav_panel.dart';
import '../widgets/overlays.dart';
import 'routes.dart';

/// Navigation helpers for screens.
extension NovaNavigation on BuildContext {
  /// Opens a top-level place (replaces the current page).
  void novaGo(String route, {Object? arguments}) =>
      Navigator.of(this).pushReplacementNamed(route, arguments: arguments);

  /// Opens a page on top (details, editors). Pop with Navigator.pop.
  Future<T?> novaPush<T>(String route, {Object? arguments}) =>
      Navigator.of(this).pushNamed<T>(route, arguments: arguments);
}

/// Lets screens open the phone drawer.
class ShellScope extends InheritedWidget {
  const ShellScope({super.key, required this.openDrawer, required this.hasSidebar, required super.child});

  final VoidCallback openDrawer;

  /// True on desktop width, where the sidebar is always visible.
  final bool hasSidebar;

  static ShellScope? maybeOf(BuildContext context) => context.dependOnInheritedWidgetOfExactType<ShellScope>();

  @override
  bool updateShouldNotify(ShellScope old) => old.hasSidebar != hasSidebar;
}

/// The responsive shell: at 860px and wider a fixed 280px sidebar; narrower,
/// the same content in a drawer behind the menu button ([NovaTopBar]).
class NovaShell extends StatefulWidget {
  const NovaShell({super.key, required this.child, this.current, this.drawerOpen = false, this.highlightChat = false});

  final Widget child;
  final NovaDestination? current;
  final bool drawerOpen;

  /// Mark the open chat in Recent (on the chat screen only).
  final bool highlightChat;

  @override
  State<NovaShell> createState() => _NovaShellState();
}

class _NovaShellState extends State<NovaShell> {
  late bool _open = widget.drawerOpen;

  void _select(BuildContext context, NovaDestination d) {
    setState(() => _open = false);
    final host = context.host;
    switch (d) {
      case NovaDestination.newChat:
        host.chatNew();
        context.novaGo(NovaRoutes.main);
      case NovaDestination.talk:
        context.novaPush(NovaRoutes.talk);
      case NovaDestination.scheduled:
        context.novaGo(NovaRoutes.scheduled);
      case NovaDestination.memory:
        context.novaGo(NovaRoutes.memory);
      case NovaDestination.activity:
        context.novaGo(NovaRoutes.activity);
      case NovaDestination.searchChats:
        context.novaGo(NovaRoutes.searchChats);
      case NovaDestination.settings:
        context.novaGo(NovaRoutes.settings);
    }
  }

  void _openChat(BuildContext context, String id) {
    setState(() => _open = false);
    context.host.chatOpen(id);
    context.novaGo(NovaRoutes.chat);
  }

  Widget _panel(BuildContext context, {required bool drawer}) => HostStreamBuilder<List<ChatEntry>>(
        stream: (h) => h.chatList,
        initial: const [],
        builder: (context, chats) => HostStreamBuilder<ChatState>(
          stream: (h) => h.chatState,
          initial: const ChatState(),
          builder: (context, chat) => NavPanel(
            drawer: drawer,
            current: widget.current,
            currentChatId: widget.highlightChat ? chat.chatId : null,
            recent: [for (final c in chats) NavChat(c.id, c.title)],
            onSelect: (d) => _select(context, d),
            onOpenChat: (id) => _openChat(context, id),
          ),
        ),
      );

  @override
  Widget build(BuildContext context) {
    final wide = !isPhoneWidth(context);
    if (wide) {
      return ShellScope(
        openDrawer: () {},
        hasSidebar: true,
        child: Row(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          _panel(context, drawer: false),
          Expanded(child: widget.child),
        ]),
      );
    }
    final d = NovaMotion.of(context, NovaMotion.slow);
    return ShellScope(
      openDrawer: () => setState(() => _open = true),
      hasSidebar: false,
      child: Stack(children: [
        Positioned.fill(child: ExcludeSemantics(excluding: _open, child: widget.child)),
        Positioned.fill(
          child: IgnorePointer(
            ignoring: !_open,
            child: AnimatedOpacity(
              opacity: _open ? 1 : 0,
              duration: d,
              curve: NovaMotion.curve,
              child: Semantics(
                label: 'Close menu',
                button: true,
                onTap: () => setState(() => _open = false),
                child: GestureDetector(
                  onTap: () => setState(() => _open = false),
                  child: const ColoredBox(color: NovaColors.scrim),
                ),
              ),
            ),
          ),
        ),
        AnimatedPositioned(
          duration: d,
          curve: NovaMotion.curve,
          top: 0,
          bottom: 0,
          left: _open ? 0 : -330,
          child: Offstage(
            offstage: !_open && d == Duration.zero,
            child: _panel(context, drawer: true),
          ),
        ),
      ]),
    );
  }
}

/// The top bar of a shell screen: the menu button on a phone (a 48px space on
/// desktop), an optional centred title, and up to three actions at the end.
class NovaTopBar extends StatelessWidget {
  const NovaTopBar({super.key, this.title, this.actions = const [], this.leading});

  final String? title;
  final List<Widget> actions;

  /// Replaces the menu button (e.g. a back button on a detail page).
  final Widget? leading;

  @override
  Widget build(BuildContext context) {
    final shell = ShellScope.maybeOf(context);
    final phone = shell != null ? !shell.hasSidebar : isPhoneWidth(context);
    final top = MediaQuery.viewPaddingOf(context).top;
    final lead = leading ??
        (phone && shell != null
            ? NovaIconButton(icon: NovaIcons.menu, semanticLabel: 'Menu', iconSize: 22, onPressed: shell.openDrawer)
            : const SizedBox(width: 48, height: 48));
    // Balance the title: same width on both sides.
    final sideCount = actions.length > 1 ? actions.length : 1;
    return Padding(
      padding: EdgeInsets.fromLTRB(8, 12 + top, 8, 4),
      child: Row(children: [
        lead,
        if (title != null) ...[
          SizedBox(width: 48.0 * (sideCount - 1)),
          Expanded(
            child: Semantics(
              header: true,
              child: Text(title!, textAlign: TextAlign.center, maxLines: 1, overflow: TextOverflow.ellipsis, style: NovaText.rowTitle.weight(600)),
            ),
          ),
        ] else
          const Spacer(),
        if (title != null && actions.isEmpty) const SizedBox(width: 48),
        ...actions,
      ]),
    );
  }
}

/// A back button for pages pushed on top.
class NovaBackButton extends StatelessWidget {
  const NovaBackButton({super.key, this.onPressed});
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) => NovaIconButton(
        icon: NovaIcons.chevronLeft,
        semanticLabel: 'Back',
        iconSize: 22,
        onPressed: onPressed ?? () => Navigator.of(context).maybePop(),
      );
}
