import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import 'settings_parts.dart';

/// Phone controls (canvas board "PhoneControls"): what NovaAgent may do on
/// this phone, from the `perm.status` topic. Switches call `perm.request`
/// (a runtime dialog, or the system page when Android needs it); turning
/// screen control off opens the accessibility page (`perm.openSettings`).
class PhoneControlsScreen extends StatefulWidget {
  const PhoneControlsScreen({super.key});

  @override
  State<PhoneControlsScreen> createState() => _PhoneControlsScreenState();
}

class _PhoneControlsScreenState extends State<PhoneControlsScreen> {
  NovaHost? _host;
  StreamSubscription<PermStatus>? _sub;
  PermStatus? _status;
  Object? _error;
  bool _unsupported = false;
  String? _asking;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h == _host) return;
    _host = h;
    _load();
  }

  void _load() {
    final h = _host!;
    setState(() {
      _error = null;
      _unsupported = false;
    });
    _sub?.cancel();
    _sub = h.permStatusUpdates.listen(_onStatus, onError: _onError);
    h.permStatus().then((s) {
      if (mounted && _status == null) _onStatus(s);
    }, onError: _onError);
  }

  void _onStatus(PermStatus s) => setState(() {
        _status = s;
        _unsupported = !s.supported;
        _error = null;
      });

  void _onError(Object e) {
    if (!mounted) return;
    setState(() {
      if (e is NovaUnsupported) {
        _unsupported = true;
      } else if (_status == null) {
        _error = e;
      }
    });
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<void> _request(String permission, String what) async {
    setState(() => _asking = permission);
    try {
      final r = await _host!.permRequest(permission);
      if (!mounted) return;
      if (!r.granted && !r.openedSettings) {
        showNovaSnackbar(context, "NovaAgent can't use $what until you allow it.");
      }
      // A granted runtime permission doesn't resume the activity: read again.
      final s = await _host!.permStatus();
      if (mounted) _onStatus(s);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't open that. Try again.");
    } finally {
      if (mounted) setState(() => _asking = null);
    }
  }

  Future<void> _openPage(String page) async {
    try {
      await _host!.permOpenSettings(page);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't open Settings. Try again.");
    }
  }

  Widget _switch(String key, bool value, String label, String what) => NovaSwitch(
        value: value,
        semanticLabel: label,
        onChanged: _asking != null ? null : (_) => _request(key, what),
      );

  @override
  Widget build(BuildContext context) {
    final s = _status;
    final List<Widget> children;
    if (_unsupported) {
      children = [
        Padding(
          padding: const EdgeInsets.only(top: 24),
          child: NovaEmptyState(
            icon: NovaIcons.phone,
            title: 'Not on this device',
            message: 'Phone controls are for Android phones. Here NovaAgent asks the system each time it needs something.',
          ),
        ),
      ];
    } else if (s == null && _error != null) {
      children = [SettingsError(message: "Couldn't read what NovaAgent may do.", onRetry: _load)];
    } else if (s == null) {
      children = [const SettingsLoading()];
    } else {
      final shizuku = s.shizuku;
      children = [
        SettingsSection(title: 'Access', children: [
          SettingsItem(
            title: 'Screen control',
            description: 'Tap and type in other apps when you ask',
            trailing: s.screenControl
                ? CompactButton(
                    label: 'Turn off',
                    kind: CompactKind.outlined,
                    semanticLabel: 'Turn off screen control',
                    onPressed: () => _openPage('accessibility'),
                  )
                : CompactButton(
                    label: 'Turn on',
                    kind: CompactKind.tonal,
                    semanticLabel: 'Turn on screen control',
                    onPressed: () => context.novaPush<void>(Flow7Routes.screenControlOn),
                  ),
          ),
          SettingsItem(
            title: 'Notifications',
            description: 'Read recent notifications for “What did I miss?”',
            trailing: _switch('readNotifications', s.readNotifications, 'Notifications', 'your notifications'),
          ),
          SettingsItem(
            title: 'Files',
            description: 'Find, read and make files',
            trailing: _switch('files', s.files, 'Files', 'your files'),
          ),
          SettingsItem(
            title: 'Calendar',
            description: 'Read and add events',
            trailing: _switch('calendar', s.calendar, 'Calendar', 'your calendar'),
          ),
        ]),
        SettingsSection(title: 'System toggles', children: [
          SettingsItem(
            title: 'Shizuku',
            description: 'Needed for some toggles, such as Wi-Fi',
            trailing: shizuku == true
                ? const SettingsValue('Ready')
                : CompactButton(
                    label: 'Set up',
                    kind: CompactKind.outlined,
                    semanticLabel: 'Set up Shizuku',
                    onPressed: _asking != null ? null : () => _request('shizuku', 'Shizuku'),
                  ),
          ),
        ]),
      ];
    }
    return SettingsPage(
      title: 'Phone controls',
      subtitle: 'What NovaAgent may do on this phone. Sending, deleting and switching settings always ask first.',
      children: children,
    );
  }
}
