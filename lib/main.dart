import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'i18n.dart';
import 'model_manager_page.dart';
import 'models.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const LumenSubApp());
}

class LumenSubApp extends StatelessWidget {
  const LumenSubApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'LumenSub NPU',
      debugShowCheckedModeBanner: false,
      theme: ThemeData.dark(useMaterial3: true).copyWith(
        scaffoldBackgroundColor: const Color(0xFF0E1117),
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF4FA3FF),
          brightness: Brightness.dark,
        ),
        cardTheme: const CardThemeData(
          color: Color(0xFF161B22),
          elevation: 0,
          margin: EdgeInsets.only(bottom: 12),
        ),
      ),
      home: const HomePage(),
    );
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> with WidgetsBindingObserver {
  static const _method = MethodChannel('com.lumensub.npu_live_subtitle/engine');
  static const _events = EventChannel('com.lumensub.npu_live_subtitle/events');

  StreamSubscription? _eventSub;

  String _uiLang = AppI18n.detectDefaultLang();
  bool _running = false;
  bool _llmReady = false;
  bool _asrReady = false;
  String _statusText = 'Stopped';

  // Permissions
  bool _permOverlay = false;
  bool _permMic = false;
  bool _permStorage = false;
  bool _filesOk = false;

  // Managed Model Profiles
  List<ModelProfile> _models = ModelProfile.defaults();
  String _activeModelId = ModelProfile.defaults().first.id;

  // Global Audio, Language & Overlay settings
  String _audioSource = 'playback';
  String _sourceLang = 'auto';
  String _targetLang = 'zh';
  String _displayMode = 'bilingual';
  bool _showHistory = false;
  double _bgOpacity = 0.88;
  double _textOpacity = 1.0;
  double _controlsOpacity = 0.95;

  // VAD & Interim Tuning
  bool _speculativeInterim = true;
  int _interimIntervalMs = 850;
  double _vadMinSilenceSec = 0.18;
  double _vadMaxSpeechSec = 2.6;
  double _vadThreshold = 0.38;
  int _historyLines = 1;
  int _minChars = 3;

  // Glossaries & Cloud Generator
  String _activeGlossaryId = '';
  List<Map<String, dynamic>> _glossaries = [];
  bool _generatingGlossary = false;
  final List<Map<String, String>> _historyEntries = [];

  final _cloudBaseCtrl = TextEditingController();
  final _cloudKeyCtrl = TextEditingController();
  final _cloudModelCtrl = TextEditingController();
  final _exaKeyCtrl = TextEditingController();
  final _topicCtrl = TextEditingController();
  final _asrPathCtrl = TextEditingController();

  // Live output
  String _lastOriginal = '';
  String _lastTranslated = '';
  int _lastLatencyMs = 0;
  double _lastTps = 0.0;
  final List<String> _logs = [];

  String t(String k) => AppI18n.t(_uiLang, k);

  ModelProfile get _activeModel => _models.firstWhere(
        (m) => m.id == _activeModelId,
        orElse: () => _models.first,
      );

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _loadPrefs();
    _listenEvents();
    _refreshStatus();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _eventSub?.cancel();
    _cloudBaseCtrl.dispose();
    _cloudKeyCtrl.dispose();
    _cloudModelCtrl.dispose();
    _exaKeyCtrl.dispose();
    _topicCtrl.dispose();
    _asrPathCtrl.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _refreshStatus();
    }
  }

  Future<void> _loadPrefs() async {
    final p = await SharedPreferences.getInstance();
    setState(() {
      _uiLang = p.getString('uiLang') ?? AppI18n.detectDefaultLang();
      _models = ModelProfile.decodeList(p.getString('modelProfiles'));
      _activeModelId = p.getString('activeModelId') ?? _models.first.id;
      if (!_models.any((m) => m.id == _activeModelId)) {
        _activeModelId = _models.first.id;
      }
      _audioSource = p.getString('audioSource') ?? 'playback';
      _sourceLang = p.getString('sourceLang') ?? 'auto';
      _targetLang = p.getString('targetLang') ?? 'zh';
      _displayMode = p.getString('displayMode') ?? 'bilingual';
      _showHistory = p.getBool('showHistory') ?? false;
      _bgOpacity = p.getDouble('bgOpacity') ?? 0.88;
      _textOpacity = p.getDouble('textOpacity') ?? 1.0;
      _controlsOpacity = p.getDouble('controlsOpacity') ?? 0.95;
      _speculativeInterim = p.getBool('speculativeInterim') ?? true;
      _interimIntervalMs = p.getInt('interimIntervalMs') ?? 850;
      _vadMinSilenceSec = p.getDouble('vadMinSilenceSec') ?? 0.18;
      _vadMaxSpeechSec = p.getDouble('vadMaxSpeechSec') ?? 2.6;
      _vadThreshold = p.getDouble('vadThreshold') ?? 0.38;
      _historyLines = p.getInt('historyLines') ?? 1;
      _minChars = p.getInt('minChars') ?? 3;
      _activeGlossaryId = p.getString('activeGlossaryId') ?? '';
      _cloudBaseCtrl.text = p.getString('cloudApiBase') ?? '';
      _cloudKeyCtrl.text = p.getString('cloudApiKey') ?? '';
      _cloudModelCtrl.text = p.getString('cloudModel') ?? '';
      _exaKeyCtrl.text = p.getString('exaApiKey') ?? '';
      _topicCtrl.text = p.getString('manualTopic') ?? '';
      _asrPathCtrl.text = p.getString('asrDirPath') ?? '';
    });
    await _loadGlossaries();
    await _checkFiles();
  }

  Future<void> _loadGlossaries() async {
    try {
      final list = await _method.invokeMethod<List>('listGlossaries');
      if (list != null && mounted) {
        setState(() {
          _glossaries = list.map((e) => Map<String, dynamic>.from(e as Map)).toList();
          if (_activeGlossaryId.isNotEmpty && !_glossaries.any((g) => g['id'] == _activeGlossaryId)) {
            _activeGlossaryId = '';
          }
        });
      }
    } catch (_) {}
  }

  Future<void> _savePrefs() async {
    final p = await SharedPreferences.getInstance();
    await p.setString('uiLang', _uiLang);
    await p.setString('modelProfiles', ModelProfile.encodeList(_models));
    await p.setString('activeModelId', _activeModelId);
    await p.setString('audioSource', _audioSource);
    await p.setString('sourceLang', _sourceLang);
    await p.setString('targetLang', _targetLang);
    await p.setString('displayMode', _displayMode);
    await p.setBool('showHistory', _showHistory);
    await p.setDouble('bgOpacity', _bgOpacity);
    await p.setDouble('textOpacity', _textOpacity);
    await p.setDouble('controlsOpacity', _controlsOpacity);
    await p.setBool('speculativeInterim', _speculativeInterim);
    await p.setInt('interimIntervalMs', _interimIntervalMs);
    await p.setDouble('vadMinSilenceSec', _vadMinSilenceSec);
    await p.setDouble('vadMaxSpeechSec', _vadMaxSpeechSec);
    await p.setDouble('vadThreshold', _vadThreshold);
    await p.setInt('historyLines', _historyLines);
    await p.setInt('minChars', _minChars);
    await p.setString('activeGlossaryId', _activeGlossaryId);
    await p.setString('cloudApiBase', _cloudBaseCtrl.text.trim());
    await p.setString('cloudApiKey', _cloudKeyCtrl.text.trim());
    await p.setString('cloudModel', _cloudModelCtrl.text.trim());
    await p.setString('exaApiKey', _exaKeyCtrl.text.trim());
    await p.setString('manualTopic', _topicCtrl.text.trim());
    await p.setString('asrDirPath', _asrPathCtrl.text.trim());

    if (_running) {
      await _method.invokeMethod('updateRuntimeConfig', _buildConfigMap());
    }
  }

  Map<String, dynamic> _buildConfigMap() {
    final m = _activeModel;
    return {
      'modelType': m.type,
      'llmModelPath': m.filePath,
      'cloudApiBase': m.apiBase,
      'cloudApiKey': m.apiKey,
      'cloudModel': m.modelName,
      'cloudReasoningEnabled': m.cloudReasoningEnabled,
      'cloudReasoningEffort': m.cloudReasoningEffort,
      'temperature': m.temperature,
      'backend': m.backend,
      'contextSize': m.contextSize,
      'ledgerMode': 'auto',
      'thinkingLevel': m.thinkingLevel,
      'antiRepeat': m.antiRepeat,
      'asrDirPath': _asrPathCtrl.text.trim(),
      'sourceLang': _sourceLang,
      'targetLang': _targetLang,
      'audioSource': _audioSource,
      'activeGlossaryId': _activeGlossaryId,
      'speculativeInterim': _speculativeInterim,
      'interimIntervalMs': _interimIntervalMs,
      'vadMinSilenceSec': _vadMinSilenceSec,
      'vadMaxSpeechSec': _vadMaxSpeechSec,
      'vadThreshold': _vadThreshold,
      'historyLines': _historyLines,
      'minChars': _minChars,
      'displayMode': _displayMode,
      'showHistory': _showHistory,
      'bgOpacity': _bgOpacity,
      'textOpacity': _textOpacity,
      'controlsOpacity': _controlsOpacity,
      'port': 18098,
    };
  }

  void _listenEvents() {
    _eventSub = _events.receiveBroadcastStream().listen((raw) {
      if (raw is! Map) return;
      final type = raw['type'] as String? ?? '';
      if (!mounted) return;
      setState(() {
        if (type == 'log') {
          final msg = raw['message']?.toString() ?? '';
          _logs.insert(0, msg);
          if (_logs.length > 60) _logs.removeLast();
        } else if (type == 'state') {
          _running = raw['running'] == true;
          _llmReady = raw['llmReady'] == true;
          _asrReady = raw['asrReady'] == true;
          _statusText = raw['statusText']?.toString() ?? '';
        } else if (type == 'subtitle') {
          _lastOriginal = raw['original']?.toString() ?? '';
          _lastTranslated = raw['translated']?.toString() ?? '';
          if (raw['isFinal'] == true) {
            _lastLatencyMs = (raw['latencyMs'] as num?)?.toInt() ?? 0;
            _lastTps = (raw['tokPerSec'] as num?)?.toDouble() ?? 0.0;
            if (_lastOriginal.isNotEmpty || _lastTranslated.isNotEmpty) {
              _historyEntries.insert(0, {'src': _lastOriginal, 'tr': _lastTranslated});
              if (_historyEntries.length > 120) _historyEntries.removeLast();
            }
          }
        } else if (type == 'ui_sync') {
          if (raw['displayMode'] is String) _displayMode = raw['displayMode'] as String;
          if (raw['showHistory'] is bool) _showHistory = raw['showHistory'] as bool;
          if (raw['activeGlossaryId'] is String) _activeGlossaryId = raw['activeGlossaryId'] as String;
        }
      });
    });
  }

  Future<void> _refreshStatus() async {
    try {
      final res = await _method.invokeMethod<Map>('getPermissionsStatus');
      if (res != null && mounted) {
        setState(() {
          _permOverlay = res['overlay'] == true;
          _permMic = res['mic'] == true;
          _permStorage = res['storage'] == true;
          _running = res['running'] == true;
        });
      }
    } catch (_) {}
    await _checkFiles();
  }

  Future<void> _checkFiles() async {
    try {
      final res = await _method.invokeMethod<Map>('checkFiles', {
        'llmModelPath': _activeModel.filePath,
        'asrDirPath': _asrPathCtrl.text.trim(),
      });
      if (res != null && mounted) {
        final llmOk = _activeModel.type == 'cloud' || res['llmExists'] == true;
        setState(() {
          _filesOk = llmOk &&
              res['asrModelExists'] == true &&
              res['asrTokensExists'] == true &&
              res['vadExists'] == true;
        });
      }
    } catch (_) {}
  }

  Future<void> _openModelManager() async {
    final result = await Navigator.push<Map<String, dynamic>>(
      context,
      MaterialPageRoute(
        builder: (_) => ModelManagerPage(
          uiLang: _uiLang,
          initialModels: _models,
          initialActiveId: _activeModelId,
          methodChannel: _method,
        ),
      ),
    );
    if (result != null && mounted) {
      setState(() {
        _models = (result['models'] as List<ModelProfile>);
        _activeModelId = result['activeId'] as String;
      });
      await _savePrefs();
      await _checkFiles();
    }
  }

  Future<void> _toggleService() async {
    await _savePrefs();
    if (_running) {
      await _method.invokeMethod('stopEngine');
    } else {
      await _method.invokeMethod('startEngine', _buildConfigMap());
    }
  }

  Future<void> _testTranslate() async {
    await _method.invokeMethod(
      'testTranslate',
      '刻々帝の力を使えば、時間を操ることができるわ。',
    );
  }

  @override
  Widget build(BuildContext context) {
    final model = _activeModel;
    final permsMissing = !(_permOverlay && _permMic && _permStorage);

    return Scaffold(
      appBar: AppBar(
        backgroundColor: const Color(0xFF0E1117),
        title: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(t('app_title'), style: const TextStyle(fontWeight: FontWeight.bold, fontSize: 18)),
            Text(
              t('subtitle_tagline'),
              style: TextStyle(fontSize: 11, color: Colors.grey.shade400),
            ),
          ],
        ),
        actions: [
          PopupMenuButton<String>(
            icon: const Icon(Icons.language),
            onSelected: (lang) {
              setState(() => _uiLang = lang);
              _savePrefs();
            },
            itemBuilder: (_) => const [
              PopupMenuItem(value: 'zh', child: Text('简体中文')),
              PopupMenuItem(value: 'en', child: Text('English')),
              PopupMenuItem(value: 'ja', child: Text('日本語')),
            ],
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(14),
        children: [
          // 1. Control & Status Hero Card
          Card(
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
              side: BorderSide(color: _running ? const Color(0xFF4FA3FF) : Colors.white12),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      Icon(
                        _running ? Icons.bolt : Icons.power_settings_new,
                        color: _running ? const Color(0xFF56D364) : Colors.grey,
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          _running ? _statusText : t('status_stopped'),
                          style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600),
                        ),
                      ),
                      _statusChip(t('llm_ready'), _llmReady),
                      const SizedBox(width: 6),
                      _statusChip(t('asr_ready'), _asrReady),
                    ],
                  ),
                  const SizedBox(height: 14),
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton.icon(
                          onPressed: _toggleService,
                          style: FilledButton.styleFrom(
                            backgroundColor: _running ? const Color(0xFFDA3633) : const Color(0xFF238636),
                            padding: const EdgeInsets.symmetric(vertical: 13),
                          ),
                          icon: Icon(_running ? Icons.stop : Icons.play_arrow),
                          label: Text(_running ? t('stop') : t('start')),
                        ),
                      ),
                      if (_running && _llmReady) ...[
                        const SizedBox(width: 10),
                        OutlinedButton(
                          onPressed: _testTranslate,
                          style: OutlinedButton.styleFrom(
                            padding: const EdgeInsets.symmetric(vertical: 13, horizontal: 14),
                          ),
                          child: Text(t('test_btn')),
                        ),
                      ],
                    ],
                  ),
                ],
              ),
            ),
          ),

          // 2. Live Preview
          if (_lastOriginal.isNotEmpty || _lastTranslated.isNotEmpty)
            Card(
              shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(t('live_feed'), style: const TextStyle(fontSize: 12, color: Color(0xFF8CC8FF))),
                        const Spacer(),
                        if (_lastLatencyMs > 0)
                          Text(
                            '${_lastLatencyMs}ms · ${_lastTps.toStringAsFixed(1)} tok/s',
                            style: const TextStyle(fontSize: 11, color: Color(0xFF56D364)),
                          ),
                      ],
                    ),
                    const SizedBox(height: 6),
                    Text(_lastOriginal, style: TextStyle(fontSize: 13, color: Colors.grey.shade400)),
                    const SizedBox(height: 4),
                    Text(_lastTranslated, style: const TextStyle(fontSize: 16, fontWeight: FontWeight.w600)),
                  ],
                ),
              ),
            ),

          // 3. Compact Active Model Card -> opens dedicated ModelManagerPage
          Card(
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
            child: ListTile(
              contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
              leading: CircleAvatar(
                backgroundColor: model.type == 'cloud' ? const Color(0xFF1F3247) : const Color(0xFF1B3A24),
                child: Icon(
                  model.type == 'cloud' ? Icons.cloud : Icons.memory,
                  color: model.type == 'cloud' ? const Color(0xFF6CB6FF) : const Color(0xFF56D364),
                ),
              ),
              title: Text(model.name, style: const TextStyle(fontWeight: FontWeight.w600)),
              subtitle: Text(
                '${t('active_model')} · ${model.summaryLine()}',
                style: TextStyle(fontSize: 12, color: Colors.grey.shade400),
              ),
              trailing: FilledButton.tonal(
                onPressed: _openModelManager,
                child: Text(t('manage_models')),
              ),
              onTap: _openModelManager,
            ),
          ),

          // 4. Audio, Languages & Overlay Display Card
          Card(
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(t('section_subtitle'), style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                  const SizedBox(height: 10),
                  Row(
                    children: [
                      Expanded(
                        child: DropdownButtonFormField<String>(
                          initialValue: _sourceLang,
                          decoration: InputDecoration(labelText: t('source_lang'), border: const OutlineInputBorder(), isDense: true),
                          items: [
                            DropdownMenuItem(value: 'auto', child: Text(t('lang_auto'))),
                            const DropdownMenuItem(value: 'ja', child: Text('日本語')),
                            const DropdownMenuItem(value: 'en', child: Text('English')),
                            const DropdownMenuItem(value: 'zh', child: Text('中文')),
                            const DropdownMenuItem(value: 'ko', child: Text('한국어')),
                            const DropdownMenuItem(value: 'yue', child: Text('粵語')),
                          ],
                          onChanged: (v) {
                            if (v == null) return;
                            setState(() => _sourceLang = v);
                            _savePrefs();
                          },
                        ),
                      ),
                      const SizedBox(width: 10),
                      Expanded(
                        child: DropdownButtonFormField<String>(
                          initialValue: _targetLang,
                          decoration: InputDecoration(labelText: t('target_lang'), border: const OutlineInputBorder(), isDense: true),
                          items: const [
                            DropdownMenuItem(value: 'zh', child: Text('简体中文')),
                            DropdownMenuItem(value: 'en', child: Text('English')),
                            DropdownMenuItem(value: 'ja', child: Text('日本語')),
                            DropdownMenuItem(value: 'ko', child: Text('한국어')),
                            DropdownMenuItem(value: 'es', child: Text('Español')),
                            DropdownMenuItem(value: 'fr', child: Text('Français')),
                            DropdownMenuItem(value: 'de', child: Text('Deutsch')),
                          ],
                          onChanged: (v) {
                            if (v == null) return;
                            setState(() => _targetLang = v);
                            _savePrefs();
                          },
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  DropdownButtonFormField<String>(
                    initialValue: _audioSource,
                    decoration: InputDecoration(labelText: t('audio_source'), border: const OutlineInputBorder(), isDense: true),
                    items: [
                      DropdownMenuItem(value: 'playback', child: Text(t('audio_playback'))),
                      DropdownMenuItem(value: 'mic', child: Text(t('audio_mic'))),
                    ],
                    onChanged: (v) {
                      if (v == null) return;
                      setState(() => _audioSource = v);
                      _savePrefs();
                    },
                  ),
                  const SizedBox(height: 12),
                  SegmentedButton<String>(
                    segments: [
                      ButtonSegment(value: 'bilingual', label: Text(t('mode_bilingual'))),
                      ButtonSegment(value: 'translated', label: Text(t('mode_translated'))),
                      ButtonSegment(value: 'original', label: Text(t('mode_original'))),
                    ],
                    selected: {_displayMode},
                    onSelectionChanged: (sel) {
                      setState(() => _displayMode = sel.first);
                      _savePrefs();
                    },
                  ),
                  const SizedBox(height: 6),
                  SwitchListTile(
                    contentPadding: EdgeInsets.zero,
                    title: Text(t('show_history'), style: const TextStyle(fontSize: 14)),
                    subtitle: Text(t('show_history_desc'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
                    value: _showHistory,
                    onChanged: (v) {
                      setState(() => _showHistory = v);
                      _savePrefs();
                    },
                  ),
                  ExpansionTile(
                    tilePadding: EdgeInsets.zero,
                    title: Text(t('opacity_settings'), style: const TextStyle(fontSize: 13)),
                    children: [
                      _sliderHeader(t('bg_opacity'), '${(_bgOpacity * 100).round()}%'),
                      Slider(
                        value: _bgOpacity,
                        min: 0.0,
                        max: 1.0,
                        divisions: 20,
                        onChanged: (v) {
                          setState(() => _bgOpacity = double.parse(v.toStringAsFixed(2)));
                          _savePrefs();
                        },
                      ),
                      _sliderHeader(t('text_opacity'), '${(_textOpacity * 100).round()}%'),
                      Slider(
                        value: _textOpacity,
                        min: 0.20,
                        max: 1.0,
                        divisions: 16,
                        onChanged: (v) {
                          setState(() => _textOpacity = double.parse(v.toStringAsFixed(2)));
                          _savePrefs();
                        },
                      ),
                      _sliderHeader(t('controls_opacity'), '${(_controlsOpacity * 100).round()}%'),
                      Slider(
                        value: _controlsOpacity,
                        min: 0.15,
                        max: 1.0,
                        divisions: 17,
                        onChanged: (v) {
                          setState(() => _controlsOpacity = double.parse(v.toStringAsFixed(2)));
                          _savePrefs();
                        },
                      ),
                    ],
                  ),
                  Row(
                    children: [
                      Expanded(
                        child: FilledButton.tonalIcon(
                          onPressed: () async {
                            final path = await _method.invokeMethod<String>('exportSubtitles') ?? '';
                            if (!mounted) return;
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text(path.isNotEmpty ? '${t('exported_msg')} $path' : t('no_history_msg'))),
                            );
                          },
                          icon: const Icon(Icons.download, size: 18),
                          label: Text('${t('export_btn')} (${_historyEntries.length})'),
                        ),
                      ),
                      const SizedBox(width: 8),
                      OutlinedButton.icon(
                        onPressed: () async {
                          await _method.invokeMethod('clearHistory');
                          setState(() => _historyEntries.clear());
                        },
                        icon: const Icon(Icons.delete_outline, size: 18),
                        label: Text(t('clear_history')),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),

          // 5. Glossary Presets Card
          Card(
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
            child: Padding(
              padding: const EdgeInsets.all(14),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(t('section_hybrid'), style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15)),
                  const SizedBox(height: 4),
                  Text(t('hybrid_desc'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
                  const SizedBox(height: 10),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      ChoiceChip(
                        label: Text(t('glossary_none')),
                        selected: _activeGlossaryId.isEmpty,
                        onSelected: (_) {
                          setState(() => _activeGlossaryId = '');
                          _savePrefs();
                        },
                      ),
                      ..._glossaries.map((g) {
                        final id = g['id']?.toString() ?? '';
                        final name = g['name']?.toString() ?? '';
                        return InputChip(
                          label: Text(name),
                          selected: _activeGlossaryId == id,
                          onSelected: (_) {
                            setState(() => _activeGlossaryId = id);
                            _savePrefs();
                          },
                          onDeleted: () async {
                            await _method.invokeMethod('deleteGlossary', id);
                            if (_activeGlossaryId == id) _activeGlossaryId = '';
                            await _loadGlossaries();
                            await _savePrefs();
                          },
                        );
                      }),
                      ActionChip(
                        avatar: const Icon(Icons.add, size: 16),
                        label: Text(t('add_glossary')),
                        onPressed: () => _openGlossaryEditor(),
                      ),
                    ],
                  ),
                  const SizedBox(height: 10),
                  Row(
                    children: [
                      Expanded(
                        child: TextField(
                          controller: _topicCtrl,
                          decoration: InputDecoration(labelText: t('topic_input'), border: const OutlineInputBorder(), isDense: true),
                          onChanged: (_) => _savePrefs(),
                        ),
                      ),
                      const SizedBox(width: 8),
                      FilledButton.tonal(
                        onPressed: _generatingGlossary ? null : _generateGlossaryWithAi,
                        child: Text(_generatingGlossary ? t('generating') : t('gen_glossary')),
                      ),
                    ],
                  ),
                  ExpansionTile(
                    tilePadding: EdgeInsets.zero,
                    title: Text(t('cloud_api_settings'), style: const TextStyle(fontSize: 13)),
                    children: [
                      const SizedBox(height: 6),
                      TextField(
                        controller: _cloudBaseCtrl,
                        decoration: InputDecoration(labelText: t('cloud_base'), border: const OutlineInputBorder(), isDense: true),
                        onChanged: (_) => _savePrefs(),
                      ),
                      const SizedBox(height: 8),
                      TextField(
                        controller: _cloudKeyCtrl,
                        obscureText: true,
                        decoration: InputDecoration(labelText: t('cloud_key'), border: const OutlineInputBorder(), isDense: true),
                        onChanged: (_) => _savePrefs(),
                      ),
                      const SizedBox(height: 8),
                      TextField(
                        controller: _cloudModelCtrl,
                        decoration: InputDecoration(labelText: t('cloud_model'), border: const OutlineInputBorder(), isDense: true),
                        onChanged: (_) => _savePrefs(),
                      ),
                      const SizedBox(height: 8),
                      TextField(
                        controller: _exaKeyCtrl,
                        obscureText: true,
                        decoration: InputDecoration(labelText: t('exa_key'), border: const OutlineInputBorder(), isDense: true),
                        onChanged: (_) => _savePrefs(),
                      ),
                      const SizedBox(height: 8),
                    ],
                  ),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: const Color(0xFF0D1117),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: Colors.white12),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Text(t('active_glossary'), style: const TextStyle(fontSize: 12, color: Color(0xFF8CC8FF))),
                            const Spacer(),
                            if (_activeGlossaryId.isNotEmpty)
                              InkWell(
                                onTap: () {
                                  final found = _glossaries.where((g) => g['id'] == _activeGlossaryId);
                                  if (found.isNotEmpty) _openGlossaryEditor(existing: found.first);
                                },
                                child: const Icon(Icons.edit, size: 15, color: Color(0xFF8CC8FF)),
                              ),
                          ],
                        ),
                        const SizedBox(height: 4),
                        Text(_activeGlossaryPreview(), style: TextStyle(fontSize: 12, color: Colors.grey.shade300)),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),

          // 6. Collapsible Advanced Section (Permissions, VAD Tuning, ASR Path, Logs)
          Card(
            shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(14)),
            child: ExpansionTile(
              initiallyExpanded: permsMissing || !_filesOk,
              title: Text(t('advanced_settings'), style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
              childrenPadding: const EdgeInsets.fromLTRB(14, 0, 14, 14),
              children: [
                Align(
                  alignment: Alignment.centerLeft,
                  child: Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      _permChip(t('perm_overlay'), _permOverlay, () => _method.invokeMethod('openOverlaySettings')),
                      _permChip(t('perm_storage'), _permStorage, () => _method.invokeMethod('openStorageSettings')),
                      _permChip(t('perm_mic'), _permMic, () => _method.invokeMethod('requestBasicPermissions')),
                      _statusChip(_filesOk ? t('files_ok') : t('files_missing'), _filesOk),
                    ],
                  ),
                ),
                const SizedBox(height: 10),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: Text(t('spec_interim'), style: const TextStyle(fontSize: 14)),
                  subtitle: Text(t('spec_interim_desc'), style: TextStyle(fontSize: 11, color: Colors.grey.shade400)),
                  value: _speculativeInterim,
                  onChanged: (v) {
                    setState(() => _speculativeInterim = v);
                    _savePrefs();
                  },
                ),
                if (_speculativeInterim) ...[
                  _sliderHeader(t('interim_interval'), '${(_interimIntervalMs / 1000.0).toStringAsFixed(2)}s'),
                  Slider(
                    value: _interimIntervalMs.toDouble(),
                    min: 500,
                    max: 2000,
                    divisions: 15,
                    onChanged: (v) => setState(() => _interimIntervalMs = (v / 100).round() * 100),
                    onChangeEnd: (_) => _savePrefs(),
                  ),
                ],
                _sliderHeader(t('vad_silence'), '${_vadMinSilenceSec.toStringAsFixed(2)}s'),
                Slider(
                  value: _vadMinSilenceSec,
                  min: 0.10,
                  max: 0.80,
                  divisions: 14,
                  onChanged: (v) => setState(() => _vadMinSilenceSec = double.parse(v.toStringAsFixed(2))),
                  onChangeEnd: (_) => _savePrefs(),
                ),
                _sliderHeader(t('vad_max_speech'), '${_vadMaxSpeechSec.toStringAsFixed(1)}s'),
                Slider(
                  value: _vadMaxSpeechSec,
                  min: 1.5,
                  max: 8.0,
                  divisions: 13,
                  onChanged: (v) => setState(() => _vadMaxSpeechSec = double.parse(v.toStringAsFixed(1))),
                  onChangeEnd: (_) => _savePrefs(),
                ),
                _sliderHeader(t('vad_threshold'), _vadThreshold.toStringAsFixed(2)),
                Slider(
                  value: _vadThreshold,
                  min: 0.20,
                  max: 0.70,
                  divisions: 10,
                  onChanged: (v) => setState(() => _vadThreshold = double.parse(v.toStringAsFixed(2))),
                  onChangeEnd: (_) => _savePrefs(),
                ),
                _sliderHeader(t('history_lines'), '$_historyLines'),
                Slider(
                  value: _historyLines.toDouble(),
                  min: 0,
                  max: 3,
                  divisions: 3,
                  onChanged: (v) => setState(() => _historyLines = v.round()),
                  onChangeEnd: (_) => _savePrefs(),
                ),
                _sliderHeader(t('min_chars'), '$_minChars'),
                Slider(
                  value: _minChars.toDouble(),
                  min: 1,
                  max: 8,
                  divisions: 7,
                  onChanged: (v) => setState(() => _minChars = v.round()),
                  onChangeEnd: (_) => _savePrefs(),
                ),
                const SizedBox(height: 8),
                TextField(
                  controller: _asrPathCtrl,
                  decoration: InputDecoration(labelText: t('asr_path'), border: const OutlineInputBorder(), isDense: true),
                  onChanged: (_) {
                    _savePrefs();
                    _checkFiles();
                  },
                ),
                const SizedBox(height: 10),
                Container(
                  width: double.infinity,
                  height: 140,
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(color: Colors.black54, borderRadius: BorderRadius.circular(8)),
                  child: ListView.builder(
                    itemCount: _logs.length,
                    itemBuilder: (_, i) => Text(
                      _logs[i],
                      style: const TextStyle(fontSize: 10.5, fontFamily: 'monospace', color: Colors.white70),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  String _activeGlossaryPreview() {
    if (_activeGlossaryId.isEmpty) return t('glossary_empty');
    final found = _glossaries.where((g) => g['id'] == _activeGlossaryId);
    if (found.isEmpty) return t('glossary_empty');
    return found.first['content']?.toString() ?? t('glossary_empty');
  }

  Future<void> _openGlossaryEditor({Map<String, dynamic>? existing}) async {
    final nameCtrl = TextEditingController(text: existing?['name']?.toString() ?? '');
    final contentCtrl = TextEditingController(text: existing?['content']?.toString() ?? '');
    final ok = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text(existing == null ? t('add_glossary') : t('edit_glossary')),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              TextField(
                controller: nameCtrl,
                decoration: InputDecoration(labelText: t('glossary_name'), border: const OutlineInputBorder()),
              ),
              const SizedBox(height: 10),
              TextField(
                controller: contentCtrl,
                maxLines: 6,
                decoration: InputDecoration(labelText: t('glossary_content'), border: const OutlineInputBorder()),
              ),
            ],
          ),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(ctx, false), child: Text(t('cancel'))),
          FilledButton(onPressed: () => Navigator.pop(ctx, true), child: Text(t('save'))),
        ],
      ),
    );
    if (ok == true && nameCtrl.text.trim().isNotEmpty) {
      final saved = await _method.invokeMethod<Map>('saveGlossary', {
        'id': existing?['id']?.toString() ?? '',
        'name': nameCtrl.text.trim(),
        'content': contentCtrl.text.trim(),
      });
      if (saved != null) {
        _activeGlossaryId = saved['id']?.toString() ?? '';
      }
      await _loadGlossaries();
      await _savePrefs();
    }
    nameCtrl.dispose();
    contentCtrl.dispose();
  }

  Future<void> _generateGlossaryWithAi() async {
    final topic = _topicCtrl.text.trim();
    if (topic.isEmpty) return;
    await _savePrefs();
    setState(() => _generatingGlossary = true);
    try {
      final res = await _method.invokeMethod<Map>('generateGlossary', {
        'topic': topic,
        'targetLang': _targetLang,
        'cloudApiBase': _cloudBaseCtrl.text.trim(),
        'cloudApiKey': _cloudKeyCtrl.text.trim(),
        'cloudModel': _cloudModelCtrl.text.trim(),
        'exaApiKey': _exaKeyCtrl.text.trim(),
        'engineConfig': _buildConfigMap(),
      });
      if (!mounted) return;
      final ok = res?['ok'] == true;
      final status = res?['status']?.toString() ?? '';
      if (ok && res?['preset'] is Map) {
        _activeGlossaryId = (res!['preset'] as Map)['id']?.toString() ?? '';
        await _loadGlossaries();
        await _savePrefs();
      }
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(status)));
    } finally {
      if (mounted) setState(() => _generatingGlossary = false);
    }
  }

  Widget _sliderHeader(String label, String value) {
    return Row(
      mainAxisAlignment: MainAxisAlignment.spaceBetween,
      children: [
        Text(label, style: const TextStyle(fontSize: 13)),
        Text(value, style: const TextStyle(color: Color(0xFF4FA3FF), fontWeight: FontWeight.w600, fontSize: 13)),
      ],
    );
  }

  Widget _statusChip(String label, bool ok) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: ok ? const Color(0xFF1B3A24) : const Color(0xFF2B2F36),
        borderRadius: BorderRadius.circular(20),
      ),
      child: Text(
        label,
        style: TextStyle(fontSize: 10, color: ok ? const Color(0xFF56D364) : Colors.grey.shade400),
      ),
    );
  }

  Widget _permChip(String label, bool granted, VoidCallback onTap) {
    return ActionChip(
      avatar: Icon(
        granted ? Icons.check_circle : Icons.error_outline,
        size: 16,
        color: granted ? const Color(0xFF56D364) : const Color(0xFFF0B429),
      ),
      label: Text(label, style: const TextStyle(fontSize: 12)),
      onPressed: () {
        onTap();
        Future.delayed(const Duration(milliseconds: 600), _refreshStatus);
      },
    );
  }
}
