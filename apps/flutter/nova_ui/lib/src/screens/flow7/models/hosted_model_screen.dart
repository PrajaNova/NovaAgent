// Canvas board HostedModel: the one optional hosted model (Claude with the
// user's own key, or an OpenAI-compatible server). Off by default, typed
// chat only. The key goes to native only; this screen shows `hasKey`.
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../../app/shell.dart';
import '../../../host/models.dart';
import '../../../host/scope.dart';
import '../../../icons/nova_icons.dart';
import '../../../theme/tokens.dart';
import '../../../widgets/buttons.dart';
import '../../../widgets/controls.dart';
import '../../../widgets/overlays.dart';
import '../../../widgets/pressable.dart';
import 'model_format.dart';
import 'model_settings_screen.dart' show ModelRoutes;
import 'model_widgets.dart';

class HostedModelScreen extends StatefulWidget {
  const HostedModelScreen({super.key});

  @override
  State<HostedModelScreen> createState() => _HostedModelScreenState();
}

class _HostedModelScreenState extends State<HostedModelScreen> {
  HostedConnection? _conn;
  NovaSettings? _settings;
  Object? _loadError;
  bool _started = false;
  bool _editing = false;
  bool _claude = true;
  bool _busy = false;
  String? _keyError, _urlError, _modelError;
  final _key = TextEditingController();
  final _url = TextEditingController();
  final _model = TextEditingController();

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    _load();
  }

  @override
  void dispose() {
    _key.dispose();
    _url.dispose();
    _model.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    setState(() => _loadError = null);
    try {
      final host = context.host;
      final c = await host.hostedGet();
      NovaSettings? settings;
      try {
        settings = await host.settingsGet();
      } catch (_) {}
      if (!mounted) return;
      setState(() {
        _conn = c;
        _settings = settings;
        if (c.url.isNotEmpty) {
          _claude = isClaudeUrl(c.url);
          if (!_claude) {
            _url.text = c.url;
            _model.text = c.model;
          }
        }
      });
    } catch (e) {
      if (mounted) setState(() => _loadError = e);
    }
  }

  bool get _connected => _conn != null && _conn!.url.isNotEmpty;

  void _leave() {
    final nav = Navigator.of(context);
    if (_editing && _connected) {
      setState(() => _editing = false);
    } else if (nav.canPop()) {
      nav.pop();
    } else {
      context.novaGo(ModelRoutes.settings);
    }
  }

  Future<void> _connect() async {
    final key = _key.text.trim();
    final url = _claude ? kClaudeUrl : _url.text.trim();
    final model = _claude
        ? (_connected && isClaudeUrl(_conn!.url) && _conn!.model.isNotEmpty ? _conn!.model : kClaudeModel)
        : _model.text.trim();
    setState(() {
      _keyError = _claude && key.isEmpty && !(_conn?.hasKey == true && !_editing) ? 'Paste your Anthropic API key.' : null;
      _urlError = !_claude && url.isEmpty ? 'Enter the server address.' : null;
      _modelError = !_claude && model.isEmpty ? 'Enter the model name the server uses.' : null;
    });
    if (_keyError != null || _urlError != null || _modelError != null) return;
    setState(() => _busy = true);
    final host = context.host;
    try {
      await host.hostedSave(url: url, model: model, apiKey: key.isEmpty ? null : key);
      _key.clear();
      final c = await host.hostedGet();
      if (!mounted) return;
      setState(() {
        _conn = c;
        _editing = false;
      });
    } on PlatformException catch (e) {
      if (mounted) setState(() => _keyError = e.message ?? "Couldn't connect. Check the details and try again.");
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _disconnect() async {
    final ok = await showModelDialog(
      context,
      title: 'Disconnect the hosted model?',
      message: 'Your key is deleted from this device and every chat goes back to the model on your phone. You can connect again any time.',
      confirmLabel: 'Disconnect',
      icon: NovaIcons.cloud,
      danger: true,
    );
    if (ok != true || !mounted) return;
    final host = context.host;
    try {
      await host.hostedRemove();
      final c = await host.hostedGet();
      if (mounted) setState(() => _conn = c);
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't disconnect.");
    }
  }

  Future<void> _setTypedChats(bool on) async {
    try {
      await context.host.settingsSet(kHostedTypedChatsKey, on);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't save this setting yet.");
    }
  }

  @override
  Widget build(BuildContext context) => ModelsPage(
    title: 'Hosted model',
    subtitle: 'Optional. Your typed chats can go to Claude with your own key, or to an OpenAI-compatible server.',
    backTo: ModelRoutes.list,
    children: [
      ModelNote(
        icon: NovaIcons.cloud,
        text: 'Chats you send to a hosted model leave this device. The voice bubble and Talk always stay on the device. The same safety rules apply.',
      ),
      ..._body(),
      const ModelFootnote('Off by default.', padding: EdgeInsets.fromLTRB(4, 16, 4, 0)),
    ],
  );

  List<Widget> _body() {
    if (_conn == null) {
      if (_loadError != null) {
        return [
          ModelNote(
            warning: false,
            text: "Couldn't read the connection. $_loadError",
            action: NovaButton.text(label: 'Try again', onPressed: _load),
          ),
        ];
      }
      return const [
        Padding(
          padding: EdgeInsets.only(top: 24),
          child: Center(child: NovaSpinner(size: 22)),
        ),
      ];
    }
    if (_connected && !_editing) return [_connectedCard()];
    return _form();
  }

  Widget _connectedCard() {
    final c = _conn!;
    final claude = isClaudeUrl(c.url);
    return HostStreamBuilder<NovaSettings?>(
      stream: (h) => h.settings,
      initial: _settings,
      builder: (context, s) {
        final typed = s == null ? false : boolean(s.raw, kHostedTypedChatsKey);
        return ModelSection(
          top: 12,
          children: [
            ModelRowTile(
              title: claude ? 'Claude' : 'OpenAI-compatible server',
              description: ['Connected', if (!claude) c.model, c.hasKey ? 'key saved on this device' : 'no key'].join(' · '),
              trailing: const NovaTag('Connected'),
            ),
            ModelRowTile(
              title: 'Use for typed chats',
              description: 'Pick it chat by chat from the model menu',
              trailing: NovaSwitch(value: typed, semanticLabel: 'Use for typed chats', onChanged: _setTypedChats),
            ),
            ModelRowTile(
              title: 'API key',
              description: c.hasKey ? 'Paste a new key to replace this one' : 'No key saved',
              trailing: RowPillButton(
                label: c.hasKey ? 'Change key' : 'Add key',
                onPressed: () => setState(() {
                  _editing = true;
                  _claude = claude;
                }),
              ),
            ),
            ModelRowTile(
              title: 'Disconnect',
              description: 'Deletes the key from this device',
              trailing: RowPillButton(label: 'Disconnect', danger: true, onPressed: _disconnect),
            ),
          ],
        );
      },
    );
  }

  List<Widget> _form() => [
    Padding(
      padding: const EdgeInsets.only(top: 8),
      child: Semantics(
        container: true,
        label: 'Server',
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _ServerOption(
              title: 'Claude',
              description: 'With your own Anthropic API key',
              selected: _claude,
              onTap: _busy ? null : () => setState(() => _claude = true),
            ),
            const SizedBox(height: 8),
            _ServerOption(
              title: 'OpenAI-compatible server',
              description: 'Any server with the same API, such as one on your own computer',
              selected: !_claude,
              onTap: _busy ? null : () => setState(() => _claude = false),
            ),
          ],
        ),
      ),
    ),
    Padding(
      padding: const EdgeInsets.only(top: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (!_claude) ...[
            NovaTextField(
              label: 'Server address',
              controller: _url,
              placeholder: 'http://192.168.1.20:8080/v1',
              hint: 'The address of the server’s API.',
              error: _urlError,
              keyboardType: TextInputType.url,
              mono: true,
            ),
            const SizedBox(height: 16),
            NovaTextField(
              label: 'Model',
              controller: _model,
              placeholder: 'model-name',
              hint: 'The model name the server uses.',
              error: _modelError,
            ),
            const SizedBox(height: 16),
          ],
          NovaTextField(
            label: 'API key',
            controller: _key,
            obscure: true,
            placeholder: _claude ? 'sk-ant-…' : 'Optional',
            hint: _conn!.hasKey && _connected
                ? 'Kept on this device only. Leave empty to keep the saved key.'
                : 'Kept on this device only.',
            error: _keyError,
            onSubmitted: (_) => _connect(),
          ),
        ],
      ),
    ),
    Padding(
      padding: const EdgeInsets.only(top: 16),
      child: Row(
        children: [
          Expanded(
            child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: _busy ? null : _leave),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: NovaButton.filled(
              label: 'Test and connect',
              loading: _busy,
              loadingLabel: 'Connecting…',
              expand: true,
              onPressed: _connect,
            ),
          ),
        ],
      ),
    ),
  ];
}

/// A radio card (Claude / OpenAI-compatible server).
class _ServerOption extends StatelessWidget {
  const _ServerOption({required this.title, required this.description, required this.selected, required this.onTap});
  final String title, description;
  final bool selected;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) => Semantics(
    inMutuallyExclusiveGroup: true,
    checked: selected,
    child: Pressable(
      onTap: onTap,
      radius: BorderRadius.circular(18),
      semanticLabel: '$title. $description',
      excludeChildSemantics: true,
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        padding: EdgeInsets.symmetric(horizontal: selected ? 15 : 16, vertical: selected ? 13 : 14),
        decoration: BoxDecoration(
          color: selected || s.hovered ? const Color.fromRGBO(255, 255, 255, 0.8) : const Color.fromRGBO(255, 255, 255, 0.5),
          borderRadius: BorderRadius.circular(18),
          border: Border.all(color: selected ? NovaColors.indigo : NovaColors.liteEdge, width: selected ? 2 : 1),
        ),
        child: Row(
          children: [
            Container(
              width: 22,
              height: 22,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                border: Border.all(color: selected ? NovaColors.indigo : NovaColors.switchOff, width: selected ? 7 : 2),
              ),
            ),
            const SizedBox(width: 14),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(title, style: NovaText.rowTitle.weight(600)),
                  Text(description, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                ],
              ),
            ),
          ],
        ),
      ),
    ),
  );
}
