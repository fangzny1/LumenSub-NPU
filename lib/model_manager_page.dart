import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'i18n.dart';
import 'models.dart';

class _RecommendedModel {
  final String key;
  final String title;
  final String descKey;
  final String hfUrl;
  final List<String> matchTokens;
  final int defaultCtx;
  final double defaultTemp;

  const _RecommendedModel({
    required this.key,
    required this.title,
    required this.descKey,
    required this.hfUrl,
    required this.matchTokens,
    required this.defaultCtx,
    required this.defaultTemp,
  });
}

const _kRecommended = [
  _RecommendedModel(
    key: 'galtransl',
    title: 'GalTransl-v4-4B-2601 (Q5_K_S)',
    descKey: 'rec_galtransl_desc',
    hfUrl: 'https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601',
    matchTokens: ['galtransl-v4-4b', 'galtransl_v4_4b', 'galtransl'],
    defaultCtx: 2048,
    defaultTemp: 0.25,
  ),
  _RecommendedModel(
    key: 'nanbeige',
    title: 'Nanbeige4.3-3B-GGUF (Q4_K_M)',
    descKey: 'rec_nanbeige_desc',
    hfUrl: 'https://huggingface.co/Nanbeige/Nanbeige4.3-3B-GGUF',
    matchTokens: ['nanbeige4.3-3b', 'nanbeige4.3', 'nanbeige'],
    defaultCtx: 4096,
    defaultTemp: 0.20,
  ),
];

class ModelManagerPage extends StatefulWidget {
  final String uiLang;
  final List<ModelProfile> initialModels;
  final String initialActiveId;
  final MethodChannel methodChannel;

  const ModelManagerPage({
    super.key,
    required this.uiLang,
    required this.initialModels,
    required this.initialActiveId,
    required this.methodChannel,
  });

  @override
  State<ModelManagerPage> createState() => _ModelManagerPageState();
}

class _ModelManagerPageState extends State<ModelManagerPage> {
  late List<ModelProfile> _models;
  late String _activeId;
  Map<String, bool> _pathExists = {};

  String t(String k) => AppI18n.t(widget.uiLang, k);

  @override
  void initState() {
    super.initState();
    _models = widget.initialModels.map((e) => e.copy()).toList();
    _activeId = widget.initialActiveId;
    _checkAllPaths();
  }

  Future<void> _checkAllPaths() async {
    final paths = _models.where((m) => m.type == 'local').map((m) => m.filePath).toList();
    if (paths.isEmpty) return;
    try {
      final res = await widget.methodChannel.invokeMethod<Map>('checkPathsExist', paths);
      if (res != null && mounted) {
        setState(() {
          _pathExists = res.map((k, v) => MapEntry(k.toString(), v == true));
        });
      }
    } catch (_) {}
  }

  bool _isRecommendedAdded(_RecommendedModel rec) {
    for (final m in _models) {
      if (m.type != 'local') continue;
      final exists = _pathExists[m.filePath] ?? false;
      if (!exists) continue;
      final hay = '${m.name} ${m.filePath}'.toLowerCase();
      if (rec.matchTokens.any((tok) => hay.contains(tok))) {
        return true;
      }
    }
    return false;
  }

  Future<void> _addLocalModel({_RecommendedModel? presetHint}) async {
    String? picked;
    try {
      picked = await widget.methodChannel.invokeMethod<String>('pickGgufFile');
    } catch (_) {}

    if (picked == null || picked.isEmpty) {
      if (presetHint != null) return;
    }

    final normPicked = (picked ?? '').trim();
    if (normPicked.isNotEmpty) {
      // Smart duplicate check: if exact path OR same filename already exists in list, select/update it!
      final pickedName = normPicked.split('/').last.toLowerCase();
      final dupIdx = _models.indexWhere((m) {
        if (m.type != 'local') return false;
        final existingName = m.filePath.split('/').last.toLowerCase();
        return m.filePath == normPicked || (existingName.isNotEmpty && existingName == pickedName);
      });
      if (dupIdx >= 0) {
        setState(() {
          _models[dupIdx].filePath = normPicked;
          _activeId = _models[dupIdx].id;
        });
        await _checkAllPaths();
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(t('already_added_tip'))));
        }
        return;
      }
    }

    // Auto-detect recommended settings from picked filename
    final lowerPicked = normPicked.toLowerCase();
    final matchedRec = presetHint ??
        _kRecommended.cast<_RecommendedModel?>().firstWhere(
              (r) => r != null && r.matchTokens.any((tok) => lowerPicked.contains(tok)),
              orElse: () => null,
            );

    final defaultName = normPicked.isNotEmpty
        ? normPicked.split('/').last.replaceAll('.gguf', '')
        : (matchedRec?.title ?? 'Local GGUF');

    final profile = ModelProfile(
      id: 'local_${DateTime.now().millisecondsSinceEpoch}',
      name: defaultName,
      type: 'local',
      filePath: normPicked.isNotEmpty ? normPicked : '/sdcard/Download/',
      backend: 'npu',
      contextSize: matchedRec?.defaultCtx ?? 4096,
      thinkingLevel: 'off',
      antiRepeat: true,
      temperature: matchedRec?.defaultTemp ?? 0.20,
    );

    if (!mounted) return;
    final edited = await Navigator.push<ModelProfile>(
      context,
      MaterialPageRoute(
        builder: (_) => ModelConfigPage(
          uiLang: widget.uiLang,
          profile: profile,
          methodChannel: widget.methodChannel,
        ),
      ),
    );
    if (edited != null) {
      setState(() {
        _models.add(edited);
        _activeId = edited.id;
      });
      await _checkAllPaths();
    }
  }

  Future<void> _addCloudModel() async {
    final profile = ModelProfile(
      id: 'cloud_${DateTime.now().millisecondsSinceEpoch}',
      name: 'Cloud Translator',
      type: 'cloud',
      apiBase: 'https://openrouter.ai/api/v1',
      apiKey: '',
      modelName: 'deepseek/deepseek-chat',
      cloudReasoningEnabled: false,
      cloudReasoningEffort: 'none',
      temperature: 0.20,
    );
    final edited = await Navigator.push<ModelProfile>(
      context,
      MaterialPageRoute(
        builder: (_) => ModelConfigPage(
          uiLang: widget.uiLang,
          profile: profile,
          methodChannel: widget.methodChannel,
        ),
      ),
    );
    if (edited != null) {
      setState(() {
        _models.add(edited);
        _activeId = edited.id;
      });
    }
  }

  Future<void> _editModel(int index) async {
    final edited = await Navigator.push<ModelProfile>(
      context,
      MaterialPageRoute(
        builder: (_) => ModelConfigPage(
          uiLang: widget.uiLang,
          profile: _models[index].copy(),
          methodChannel: widget.methodChannel,
        ),
      ),
    );
    if (edited != null) {
      setState(() => _models[index] = edited);
      await _checkAllPaths();
    }
  }

  void _deleteModel(int index) {
    if (_models.length <= 1) return;
    final removed = _models.removeAt(index);
    if (_activeId == removed.id) {
      _activeId = _models.first.id;
    }
    setState(() {});
    _checkAllPaths();
  }

  void _returnResult() {
    Navigator.pop(context, {'models': _models, 'activeId': _activeId});
  }

  @override
  Widget build(BuildContext context) {
    final missingRecs = _kRecommended.where((r) => !_isRecommendedAdded(r)).toList();

    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _returnResult();
      },
      child: Scaffold(
        appBar: AppBar(
          backgroundColor: const Color(0xFF0E1117),
          leading: IconButton(
            icon: const Icon(Icons.arrow_back),
            onPressed: _returnResult,
          ),
          title: Text(t('model_manager')),
        ),
        body: ListView(
          padding: const EdgeInsets.all(14),
          children: [
            Row(
              children: [
                Expanded(
                  child: FilledButton.icon(
                    onPressed: () => _addLocalModel(),
                    icon: const Icon(Icons.folder_open, size: 18),
                    label: Text(t('add_local_model')),
                  ),
                ),
                const SizedBox(width: 10),
                Expanded(
                  child: FilledButton.tonalIcon(
                    onPressed: _addCloudModel,
                    icon: const Icon(Icons.cloud_outlined, size: 18),
                    label: Text(t('add_cloud_model')),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 14),
            ...List.generate(_models.length, (i) {
              final m = _models[i];
              final selected = m.id == _activeId;
              final isLocal = m.type == 'local';
              final fileOk = !isLocal || (_pathExists[m.filePath] ?? true);

              return Card(
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(14),
                  side: BorderSide(
                    color: selected ? const Color(0xFF4FA3FF) : Colors.white12,
                    width: selected ? 1.5 : 1,
                  ),
                ),
                child: ListTile(
                  contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 6),
                  leading: CircleAvatar(
                    backgroundColor: !isLocal
                        ? const Color(0xFF1F3247)
                        : (fileOk ? const Color(0xFF1B3A24) : const Color(0xFF3A2A1A)),
                    child: Icon(
                      !isLocal ? Icons.cloud : (fileOk ? Icons.memory : Icons.warning_amber_rounded),
                      color: !isLocal
                          ? const Color(0xFF6CB6FF)
                          : (fileOk ? const Color(0xFF56D364) : const Color(0xFFF0B429)),
                    ),
                  ),
                  title: Row(
                    children: [
                      Expanded(
                        child: Text(m.name, style: const TextStyle(fontWeight: FontWeight.w600)),
                      ),
                      if (isLocal && !fileOk)
                        Container(
                          padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                          decoration: BoxDecoration(
                            color: const Color(0xFF3A2A1A),
                            borderRadius: BorderRadius.circular(6),
                          ),
                          child: Text(
                            t('missing_file_badge'),
                            style: const TextStyle(fontSize: 10, color: Color(0xFFF0B429)),
                          ),
                        ),
                    ],
                  ),
                  subtitle: Text(
                    m.summaryLine(),
                    style: TextStyle(fontSize: 12, color: Colors.grey.shade400),
                  ),
                  onTap: () => setState(() => _activeId = m.id),
                  trailing: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      IconButton(
                        icon: const Icon(Icons.tune, size: 20),
                        tooltip: t('model_settings'),
                        onPressed: () => _editModel(i),
                      ),
                      if (_models.length > 1)
                        IconButton(
                          icon: const Icon(Icons.delete_outline, size: 20, color: Color(0xFFEF9A9A)),
                          onPressed: () => _deleteModel(i),
                        ),
                    ],
                  ),
                ),
              );
            }),

            // Recommended Models Section (shows HF links; auto-marks Added if detected on disk!)
            const SizedBox(height: 12),
            Text(
              t('recommended_models'),
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: Colors.grey.shade300),
            ),
            const SizedBox(height: 8),
            ..._kRecommended.map((rec) {
              final added = !missingRecs.contains(rec);
              return Card(
                color: const Color(0xFF131720),
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(14),
                  side: const BorderSide(color: Colors.white10),
                ),
                child: Padding(
                  padding: const EdgeInsets.all(12),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(rec.title, style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 14)),
                          ),
                          if (added)
                            Container(
                              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
                              decoration: BoxDecoration(
                                color: const Color(0xFF1B3A24),
                                borderRadius: BorderRadius.circular(12),
                              ),
                              child: Text(
                                '✓ ${t('added_badge')}',
                                style: const TextStyle(fontSize: 11, color: Color(0xFF56D364)),
                              ),
                            ),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Text(t(rec.descKey), style: TextStyle(fontSize: 11.5, color: Colors.grey.shade400)),
                      const SizedBox(height: 8),
                      Row(
                        children: [
                          OutlinedButton.icon(
                            onPressed: () => widget.methodChannel.invokeMethod('openUrl', rec.hfUrl),
                            icon: const Icon(Icons.open_in_new, size: 15),
                            label: Text(t('open_hf'), style: const TextStyle(fontSize: 12)),
                          ),
                          if (!added) ...[
                            const SizedBox(width: 8),
                            FilledButton.tonalIcon(
                              onPressed: () => _addLocalModel(presetHint: rec),
                              icon: const Icon(Icons.folder_open, size: 15),
                              label: Text(t('import_file'), style: const TextStyle(fontSize: 12)),
                            ),
                          ],
                        ],
                      ),
                    ],
                  ),
                ),
              );
            }),
          ],
        ),
      ),
    );
  }
}

class ModelConfigPage extends StatefulWidget {
  final String uiLang;
  final ModelProfile profile;
  final MethodChannel methodChannel;

  const ModelConfigPage({
    super.key,
    required this.uiLang,
    required this.profile,
    required this.methodChannel,
  });

  @override
  State<ModelConfigPage> createState() => _ModelConfigPageState();
}

class _ModelConfigPageState extends State<ModelConfigPage> {
  late ModelProfile _p;
  late TextEditingController _nameCtrl;
  late TextEditingController _pathCtrl;
  late TextEditingController _baseCtrl;
  late TextEditingController _keyCtrl;
  late TextEditingController _modelCtrl;

  String t(String k) => AppI18n.t(widget.uiLang, k);

  @override
  void initState() {
    super.initState();
    _p = widget.profile.copy();
    _nameCtrl = TextEditingController(text: _p.name);
    _pathCtrl = TextEditingController(text: _p.filePath);
    _baseCtrl = TextEditingController(text: _p.apiBase);
    _keyCtrl = TextEditingController(text: _p.apiKey);
    _modelCtrl = TextEditingController(text: _p.modelName);
  }

  @override
  void dispose() {
    _nameCtrl.dispose();
    _pathCtrl.dispose();
    _baseCtrl.dispose();
    _keyCtrl.dispose();
    _modelCtrl.dispose();
    super.dispose();
  }

  Future<void> _pickFile() async {
    try {
      final path = await widget.methodChannel.invokeMethod<String>('pickGgufFile');
      if (path != null && path.isNotEmpty && mounted) {
        setState(() {
          _pathCtrl.text = path;
          if (_nameCtrl.text.trim().isEmpty || _nameCtrl.text == 'Local GGUF') {
            _nameCtrl.text = path.split('/').last.replaceAll('.gguf', '');
          }
        });
      }
    } catch (_) {}
  }

  void _save() {
    _p.name = _nameCtrl.text.trim().isEmpty ? 'Model' : _nameCtrl.text.trim();
    _p.filePath = _pathCtrl.text.trim();
    _p.apiBase = _baseCtrl.text.trim();
    _p.apiKey = _keyCtrl.text.trim();
    _p.modelName = _modelCtrl.text.trim();
    Navigator.pop(context, _p);
  }

  @override
  Widget build(BuildContext context) {
    final isLocal = _p.type == 'local';
    final ledgerActive = isLocal && _p.backend == 'npu' && _p.contextSize > 4096;

    return Scaffold(
      appBar: AppBar(
        backgroundColor: const Color(0xFF0E1117),
        title: Text(t('model_settings')),
        actions: [
          TextButton(
            onPressed: _save,
            child: Text(t('save'), style: const TextStyle(fontWeight: FontWeight.bold, fontSize: 15)),
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          TextField(
            controller: _nameCtrl,
            decoration: InputDecoration(labelText: t('model_display_name'), border: const OutlineInputBorder()),
          ),
          const SizedBox(height: 14),
          if (isLocal) ...[
            Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: _pathCtrl,
                    decoration: InputDecoration(labelText: t('llm_path'), border: const OutlineInputBorder()),
                  ),
                ),
                const SizedBox(width: 8),
                FilledButton.tonalIcon(
                  onPressed: _pickFile,
                  icon: const Icon(Icons.folder_open, size: 18),
                  label: Text(t('browse')),
                ),
              ],
            ),
            const SizedBox(height: 16),
            DropdownButtonFormField<String>(
              initialValue: _p.backend,
              decoration: InputDecoration(labelText: t('backend'), border: const OutlineInputBorder()),
              items: [
                DropdownMenuItem(value: 'npu', child: Text(t('backend_npu'))),
                DropdownMenuItem(value: 'cpu', child: Text(t('backend_cpu'))),
              ],
              onChanged: (v) => setState(() => _p.backend = v ?? 'npu'),
            ),
            const SizedBox(height: 16),
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Text(t('context_size')),
                Text(
                  '${_p.contextSize ~/ 1024}K (${_p.contextSize})${ledgerActive ? ' + Ledger' : ''}',
                  style: const TextStyle(color: Color(0xFF4FA3FF), fontWeight: FontWeight.w600),
                ),
              ],
            ),
            Slider(
              value: _p.contextSize.toDouble(),
              min: 1024,
              max: 8192,
              divisions: 7,
              onChanged: (v) => setState(() => _p.contextSize = (v / 1024).round() * 1024),
            ),
            Text(t('ledger_auto_tip'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
            const SizedBox(height: 16),
            DropdownButtonFormField<String>(
              initialValue: _p.thinkingLevel,
              decoration: InputDecoration(labelText: t('thinking_level'), border: const OutlineInputBorder()),
              items: [
                DropdownMenuItem(value: 'off', child: Text(t('think_off'))),
                DropdownMenuItem(value: 'low', child: Text(t('think_low'))),
                DropdownMenuItem(value: 'medium', child: Text(t('think_medium'))),
                DropdownMenuItem(value: 'auto', child: Text(t('think_auto'))),
              ],
              onChanged: (v) => setState(() => _p.thinkingLevel = v ?? 'off'),
            ),
            const SizedBox(height: 10),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: Text(t('anti_repeat')),
              subtitle: Text(t('anti_repeat_desc'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
              value: _p.antiRepeat,
              onChanged: (v) => setState(() => _p.antiRepeat = v),
            ),
          ] else ...[
            TextField(
              controller: _baseCtrl,
              decoration: InputDecoration(labelText: t('cloud_base'), border: const OutlineInputBorder()),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _keyCtrl,
              obscureText: true,
              decoration: InputDecoration(labelText: t('cloud_key'), border: const OutlineInputBorder()),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _modelCtrl,
              decoration: InputDecoration(labelText: t('cloud_model'), border: const OutlineInputBorder()),
            ),
            const SizedBox(height: 10),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              title: Text(t('cloud_reasoning_switch')),
              subtitle: Text(t('cloud_reasoning_desc'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
              value: _p.cloudReasoningEnabled,
              onChanged: (v) => setState(() => _p.cloudReasoningEnabled = v),
            ),
            if (_p.cloudReasoningEnabled) ...[
              const SizedBox(height: 8),
              DropdownButtonFormField<String>(
                initialValue: _p.cloudReasoningEffort,
                decoration: InputDecoration(labelText: t('thinking_level'), border: const OutlineInputBorder()),
                items: [
                  DropdownMenuItem(value: 'none', child: Text(t('think_off'))),
                  DropdownMenuItem(value: 'low', child: Text(t('think_low'))),
                  DropdownMenuItem(value: 'medium', child: Text(t('think_medium'))),
                  DropdownMenuItem(value: 'high', child: Text(t('think_high'))),
                ],
                onChanged: (v) => setState(() => _p.cloudReasoningEffort = v ?? 'none'),
              ),
            ],
          ],
          const SizedBox(height: 14),
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(t('temperature')),
              Text(_p.temperature.toStringAsFixed(2), style: const TextStyle(color: Color(0xFF4FA3FF), fontWeight: FontWeight.w600)),
            ],
          ),
          Slider(
            value: _p.temperature,
            min: 0.0,
            max: 1.0,
            divisions: 20,
            onChanged: (v) => setState(() => _p.temperature = double.parse(v.toStringAsFixed(2))),
          ),
        ],
      ),
    );
  }
}
