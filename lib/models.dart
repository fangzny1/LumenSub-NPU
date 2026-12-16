import 'dart:convert';

class ModelProfile {
  String id;
  String name;
  String type; // 'local' | 'cloud'

  // Local GGUF settings
  String filePath;
  String backend; // 'npu' | 'cpu'
  int contextSize; // 1024..8192
  String thinkingLevel; // 'off' | 'low' | 'medium' | 'auto'
  bool antiRepeat;

  // Cloud OpenAI-compatible settings
  String apiBase;
  String apiKey;
  String modelName;
  bool cloudReasoningEnabled;
  String cloudReasoningEffort; // 'none' | 'low' | 'medium' | 'high'

  // Shared generation param
  double temperature;

  ModelProfile({
    required this.id,
    required this.name,
    required this.type,
    this.filePath = '',
    this.backend = 'npu',
    this.contextSize = 4096,
    this.thinkingLevel = 'off',
    this.antiRepeat = true,
    this.apiBase = '',
    this.apiKey = '',
    this.modelName = '',
    this.cloudReasoningEnabled = false,
    this.cloudReasoningEffort = 'none',
    this.temperature = 0.20,
  });

  String summaryLine() {
    if (type == 'cloud') {
      final r = cloudReasoningEnabled ? ' · Think:$cloudReasoningEffort' : '';
      return 'Cloud · ${modelName.isNotEmpty ? modelName : apiBase}$r';
    }
    final ledger = (backend == 'npu' && contextSize > 4096) ? '+Ledger' : '';
    return '${backend.toUpperCase()} · ${contextSize ~/ 1024}K$ledger · Think:$thinkingLevel';
  }

  Map<String, dynamic> toJson() => {
        'id': id,
        'name': name,
        'type': type,
        'filePath': filePath,
        'backend': backend,
        'contextSize': contextSize,
        'thinkingLevel': thinkingLevel,
        'antiRepeat': antiRepeat,
        'apiBase': apiBase,
        'apiKey': apiKey,
        'modelName': modelName,
        'cloudReasoningEnabled': cloudReasoningEnabled,
        'cloudReasoningEffort': cloudReasoningEffort,
        'temperature': temperature,
      };

  factory ModelProfile.fromJson(Map<String, dynamic> m) => ModelProfile(
        id: m['id']?.toString() ?? DateTime.now().millisecondsSinceEpoch.toString(),
        name: m['name']?.toString() ?? 'Model',
        type: m['type']?.toString() ?? 'local',
        filePath: m['filePath']?.toString() ?? '',
        backend: m['backend']?.toString() ?? 'npu',
        contextSize: (m['contextSize'] as num?)?.toInt() ?? 4096,
        thinkingLevel: m['thinkingLevel']?.toString() ?? 'off',
        antiRepeat: m['antiRepeat'] != false,
        apiBase: m['apiBase']?.toString() ?? '',
        apiKey: m['apiKey']?.toString() ?? '',
        modelName: m['modelName']?.toString() ?? '',
        cloudReasoningEnabled: m['cloudReasoningEnabled'] == true,
        cloudReasoningEffort: m['cloudReasoningEffort']?.toString() ?? 'none',
        temperature: (m['temperature'] as num?)?.toDouble() ?? 0.20,
      );

  ModelProfile copy() => ModelProfile.fromJson(toJson());

  static List<ModelProfile> defaults() => [
        ModelProfile(
          id: 'default_galtransl_4b',
          name: 'GalTransl-v4-4B (JP→ZH)',
          type: 'local',
          filePath: '/sdcard/Download/Nanbeige-Ledger/Galtransl-v4-4B-2601-Q5_K_S.gguf',
          backend: 'npu',
          contextSize: 2048,
          thinkingLevel: 'off',
          antiRepeat: true,
          temperature: 0.25,
        ),
        ModelProfile(
          id: 'default_nanbeige_3b',
          name: 'Nanbeige4.3-3B (Ledger)',
          type: 'local',
          filePath: '/sdcard/Download/Nanbeige-Ledger/Nanbeige4.3-3B-Uncensored-Q4_K_M.gguf',
          backend: 'npu',
          contextSize: 4096,
          thinkingLevel: 'off',
          antiRepeat: true,
          temperature: 0.20,
        ),
      ];

  static String encodeList(List<ModelProfile> list) =>
      jsonEncode(list.map((e) => e.toJson()).toList());

  static List<ModelProfile> decodeList(String? raw) {
    if (raw == null || raw.isEmpty) return defaults();
    try {
      final arr = jsonDecode(raw) as List;
      final out = arr.map((e) => ModelProfile.fromJson(Map<String, dynamic>.from(e as Map))).toList();
      return out.isEmpty ? defaults() : out;
    } catch (_) {
      return defaults();
    }
  }
}
