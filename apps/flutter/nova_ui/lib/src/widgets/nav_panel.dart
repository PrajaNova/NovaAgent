import 'package:flutter/widgets.dart';

import '../icons/logo.dart';
import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import 'buttons.dart';
import 'pressable.dart';

/// Places the sidebar and drawer lead to.
enum NovaDestination { newChat, talk, scheduled, memory, activity, searchChats, settings }

/// A recent chat in the nav.
@immutable
class NavChat {
  const NavChat(this.id, this.title);
  final String id, title;
}

/// The sidebar (desktop) and drawer (phone) content: wordmark, New chat
/// (filled), Talk, Scheduled rules, Memory, Activity, Recent chats, Settings.
/// The current item uses Selected and is announced as selected. Search
/// chats is a search icon at the end of the Recent heading: it belongs to
/// the chats, and the canvas nav list stays as drawn.
class NavPanel extends StatelessWidget {
  const NavPanel({
    super.key,
    required this.onSelect,
    required this.onOpenChat,
    this.current,
    this.recent = const [],
    this.currentChatId,
    this.drawer = false,
  });

  final ValueChanged<NovaDestination> onSelect;
  final ValueChanged<String> onOpenChat;
  final NovaDestination? current;
  final List<NavChat> recent;
  final String? currentChatId;

  /// Drawer look: white, 316px, 24px right corners. Otherwise the 280px
  /// translucent sidebar with a light right edge.
  final bool drawer;

  @override
  Widget build(BuildContext context) {
    final top = MediaQuery.viewPaddingOf(context).top;
    final bottom = MediaQuery.viewPaddingOf(context).bottom;
    final body = Padding(
      padding: EdgeInsets.fromLTRB(12, 20 + top, 12, 20 + bottom),
      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        const Padding(
          padding: EdgeInsets.fromLTRB(14, 4, 14, 20),
          child: Align(alignment: Alignment.centerLeft, child: NovaWordmark()),
        ),
        _NewChat(onTap: () => onSelect(NovaDestination.newChat)),
        const SizedBox(height: 14),
        _item(NovaDestination.talk, 'Talk', NovaIcons.talk),
        const SizedBox(height: 2),
        _item(NovaDestination.scheduled, 'Scheduled rules', NovaIcons.scheduled),
        const SizedBox(height: 2),
        _item(NovaDestination.memory, 'Memory', NovaIcons.memory),
        const SizedBox(height: 2),
        _item(NovaDestination.activity, 'Activity', NovaIcons.activity),
        Padding(
          padding: const EdgeInsets.fromLTRB(14, 10, 0, 0),
          child: Row(children: [
            Expanded(
              child: Semantics(
                header: true,
                child: Text('Recent', style: NovaText.caption.weight(500).copyWith(color: NovaColors.muted)),
              ),
            ),
            NovaIconButton(
              icon: NovaIcons.search,
              semanticLabel: 'Search chats',
              iconSize: 18,
              color: current == NovaDestination.searchChats ? NovaColors.indigo : NovaColors.muted,
              onPressed: () => onSelect(NovaDestination.searchChats),
            ),
          ]),
        ),
        Expanded(
          child: ListView.separated(
            padding: EdgeInsets.zero,
            itemCount: recent.length,
            separatorBuilder: (_, _) => const SizedBox(height: 2),
            itemBuilder: (context, i) => _RecentItem(
              chat: recent[i],
              current: recent[i].id == currentChatId,
              onTap: () => onOpenChat(recent[i].id),
            ),
          ),
        ),
        _item(NovaDestination.settings, 'Settings', NovaIcons.settings),
      ]),
    );
    return Semantics(
      container: true,
      explicitChildNodes: true,
      label: 'Main',
      child: Container(
        width: drawer ? 316 : NovaSpace.sidebar,
        decoration: drawer
            ? const BoxDecoration(
                color: NovaColors.surface,
                borderRadius: BorderRadius.horizontal(right: Radius.circular(24)),
              )
            : const BoxDecoration(
                color: NovaColors.sidebar,
                border: Border(right: BorderSide(color: NovaColors.sidebarEdge)),
              ),
        child: body,
      ),
    );
  }

  Widget _item(NovaDestination d, String label, NovaIconData icon) => _NavItem(
        label: label,
        icon: icon,
        current: d == current,
        onTap: () => onSelect(d),
      );
}

class _NewChat extends StatelessWidget {
  const _NewChat({required this.onTap});
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onTap,
        semanticLabel: 'New chat',
        excludeChildSemantics: true,
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 48),
          padding: const EdgeInsets.symmetric(horizontal: 16),
          decoration: BoxDecoration(
            color: s.hovered || s.pressed ? NovaColors.indigoDeep : NovaColors.indigo,
            borderRadius: NovaRadii.rPill,
          ),
          child: Row(children: [
            NovaIcon(NovaIcons.plus, size: 18, color: NovaColors.surface, strokeWidth: 2),
            const SizedBox(width: 10),
            Text('New chat', style: NovaText.nav.weight(600).copyWith(color: NovaColors.surface)),
          ]),
        ),
      );
}

class _NavItem extends StatelessWidget {
  const _NavItem({required this.label, required this.icon, required this.current, required this.onTap});
  final String label;
  final NovaIconData icon;
  final bool current;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onTap,
        semanticLabel: label,
        selected: current,
        excludeChildSemantics: true,
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 48),
          padding: const EdgeInsets.symmetric(horizontal: 14),
          decoration: BoxDecoration(
            color: current
                ? NovaColors.selected
                : (s.hovered || s.pressed)
                    ? NovaColors.navHover
                    : const Color(0x00FFFFFF),
            borderRadius: NovaRadii.rPill,
          ),
          child: Row(children: [
            NovaIcon(icon, size: 20, color: NovaColors.ink2),
            const SizedBox(width: 12),
            Expanded(child: Text(label, style: current ? NovaText.nav.weight(600) : NovaText.nav)),
          ]),
        ),
      );
}

class _RecentItem extends StatelessWidget {
  const _RecentItem({required this.chat, required this.current, required this.onTap});
  final NavChat chat;
  final bool current;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onTap,
        semanticLabel: chat.title,
        selected: current,
        excludeChildSemantics: true,
        minSize: const Size(48, 44),
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 44),
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
          alignment: Alignment.centerLeft,
          decoration: BoxDecoration(
            color: current
                ? NovaColors.selected
                : (s.hovered || s.pressed)
                    ? NovaColors.navHover
                    : const Color(0x00FFFFFF),
            borderRadius: NovaRadii.rLg,
          ),
          child: Text(
            chat.title,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: current
                ? NovaText.labelMedium.weight(600)
                : NovaText.labelMedium.weight(400).copyWith(color: NovaColors.ink2),
          ),
        ),
      );
}
