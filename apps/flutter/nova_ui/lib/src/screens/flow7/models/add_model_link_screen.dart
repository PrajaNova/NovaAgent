// Canvas board AddModelLink ("Add a model"): a .gguf link and a name.
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../../host/scope.dart';
import '../../../widgets/buttons.dart';
import '../../../widgets/controls.dart';
import 'model_settings_screen.dart' show ModelRoutes;
import 'model_widgets.dart';

class AddModelLinkScreen extends StatefulWidget {
  const AddModelLinkScreen({super.key, this.initialUrl = ''});

  /// Prefills the link (previews).
  final String initialUrl;

  @override
  State<AddModelLinkScreen> createState() => _AddModelLinkScreenState();
}

class _AddModelLinkScreenState extends State<AddModelLinkScreen> {
  late final _url = TextEditingController(text: widget.initialUrl);
  final _name = TextEditingController();
  String? _invalid;
  bool _busy = false;

  @override
  void dispose() {
    _url.dispose();
    _name.dispose();
    super.dispose();
  }

  void _leave() {
    final nav = Navigator.of(context);
    if (nav.canPop()) {
      nav.pop();
    } else {
      nav.pushReplacementNamed(ModelRoutes.list);
    }
  }

  Future<void> _add() async {
    final url = _url.text.trim();
    if (url.isEmpty) {
      setState(() => _invalid = 'Paste a link to a .gguf file.');
      return;
    }
    setState(() {
      _busy = true;
      _invalid = null;
    });
    try {
      final name = _name.text.trim();
      final res = await context.host.modelsAdd(url: url, name: name.isEmpty ? null : name);
      if (!mounted) return;
      if (res.invalid != null) {
        setState(() => _invalid = res.invalid);
      } else {
        _leave();
      }
    } on PlatformException catch (e) {
      if (mounted) setState(() => _invalid = e.message ?? "Couldn't add it. Check the link and try again.");
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => ModelsPage(
    title: 'Add a model',
    subtitle: 'Paste a link to a .gguf file. NovaAgent checks the memory it needs before it loads.',
    backTo: ModelRoutes.list,
    children: [
      Padding(
        padding: const EdgeInsets.only(top: 16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            NovaTextField(
              label: 'Model link',
              controller: _url,
              placeholder: 'https://…/model.gguf',
              hint: 'It downloads only when you tap Add.',
              error: _invalid,
              keyboardType: TextInputType.url,
              onChanged: (_) {
                if (_invalid != null) setState(() => _invalid = null);
              },
            ),
            const SizedBox(height: 16),
            NovaTextField(
              label: 'Name',
              controller: _name,
              placeholder: 'My model',
              hint: 'Shown in the model list.',
              onSubmitted: (_) => _add(),
            ),
          ],
        ),
      ),
      Padding(
        padding: const EdgeInsets.only(top: 8),
        child: Row(
          children: [
            Expanded(
              child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: _busy ? null : _leave),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: NovaButton.filled(label: 'Add', loadingLabel: 'Adding…', loading: _busy, expand: true, onPressed: _add),
            ),
          ],
        ),
      ),
      const ModelFootnote('Models you add are not checked by NovaAgent. Use sources you trust.', padding: EdgeInsets.zero),
    ],
  );
}
