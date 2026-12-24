// Formatting shared by the model screens.
import '../../../host/models.dart';

/// The built-in default model (AGENTS.md: LFM3 1.7B QAD Q4_0).
const kDefaultModelId = 'lfm3_1_7b';

/// Claude through the user's own key (packages/runtime-hosted).
const kClaudeUrl = 'https://api.anthropic.com';
const kClaudeModel = 'claude-opus-5-5';

/// Settings fields the canvas has a switch for but `settings.set` doesn't
/// list yet (see the flow 7 report).
const kReplyStatsKey = 'replyStats';
const kHostedTypedChatsKey = 'hostedTypedChats';

bool isClaudeUrl(String url) => url.contains('api.anthropic.com');

/// "1.0 GB", "412 MB". Binary units, one decimal for GB.
String formatBytes(int? bytes) {
  if (bytes == null || bytes <= 0) return 'Size not known';
  const gb = 1024 * 1024 * 1024;
  const mb = 1024 * 1024;
  if (bytes >= gb * 0.95) return '${(bytes / gb).toStringAsFixed(1)} GB';
  return '${(bytes / mb).round()} MB';
}

/// "48K", "1.2M".
String formatCount(int n) {
  if (n >= 1000000) return '${(n / 1000000).toStringAsFixed(1)}M';
  if (n >= 1000) return '${(n / 1000).round()}K';
  return '$n';
}

/// "4,096".
String formatTokens(int n) {
  final s = '$n';
  final b = StringBuffer();
  for (var i = 0; i < s.length; i++) {
    if (i > 0 && (s.length - i) % 3 == 0) b.write(',');
    b.write(s[i]);
  }
  return b.toString();
}

int? modelSize(ModelRow r) => r.model.sizeBytes ?? (r.totalBytes > 0 ? r.totalBytes : null);

bool isDefaultModel(NovaModel m) => m.builtIn && m.id == kDefaultModelId;

/// The grey line under a model's name in the list.
String modelMeta(ModelRow r, {bool? cpu, bool loading = false, ModelSlot? slot}) {
  final size = formatBytes(modelSize(r));
  switch (r.row.state) {
    case 'Downloading':
      final pct = r.row.percent ?? (r.totalBytes > 0 ? (r.downloadedBytes * 100 ~/ r.totalBytes) : 0);
      return 'Downloading · $pct% · ${formatBytes(r.downloadedBytes)} of $size';
    case 'Error':
      return 'Download failed${r.row.message == null ? '' : ' · ${r.row.message}'}';
    case 'Ready':
      final parts = [
        if (isDefaultModel(r.model)) 'Default',
        size,
        if (loading || (r.active && slot?.state == 'Loading'))
          'Loading…'
        else if (r.active && slot?.state == 'Failed')
          "Couldn't load"
        else if (cpu != null)
          cpu ? 'CPU' : 'GPU',
      ];
      return parts.join(' · ');
    default:
      return [if (isDefaultModel(r.model)) 'Default', size, if (r.maybeTooBig) 'needs more memory'].join(' · ');
  }
}
