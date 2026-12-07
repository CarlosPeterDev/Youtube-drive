import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const native = MethodChannel('ytdrive');

void main() => runApp(MaterialApp(
      title: 'YouTube Drive',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(colorSchemeSeed: const Color(0xFFD32F2F), useMaterial3: true),
      darkTheme: ThemeData(colorSchemeSeed: const Color(0xFFD32F2F), brightness: Brightness.dark, useMaterial3: true),
      home: const Home(),
    ));

String sizeText(num bytes) {
  if (bytes < 0) return 'unknown size';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  var value = bytes.toDouble();
  var i = 0;
  while (value >= 1000 && i < units.length - 1) {
    value /= 1000;
    i++;
  }
  return '${value.toStringAsFixed(i == 0 ? 0 : 1)} ${units[i]}';
}

class DriveFile {
  DriveFile(this.name, this.links, this.added);
  String name;
  List<String> links;
  final int added;

  Map<String, dynamic> toJson() => {'name': name, 'links': links, 'added': added};
  static DriveFile fromJson(Map<String, dynamic> j) =>
      DriveFile(j['name'] as String, (j['links'] as List).cast<String>(), (j['added'] as num?)?.toInt() ?? 0);

  static List<DriveFile> parse(String? json) {
    if (json == null || json.isEmpty) return [];
    return ((jsonDecode(json) as Map<String, dynamic>)['files'] as List)
        .map((e) => DriveFile.fromJson(e as Map<String, dynamic>))
        .toList();
  }
}

class Home extends StatefulWidget {
  const Home({super.key});
  @override
  State<Home> createState() => _HomeState();
}

class _HomeState extends State<Home> {
  int tab = 0;
  String folder = '';
  Map<String, dynamic> job = {};
  Timer? timer;

  // Convert
  Map<String, dynamic>? source;
  bool uhdSupported = false, uhd = false, longParts = false, gentle = false, verify = true;
  final encodePassword = TextEditingController();

  // Restore
  List<Map<String, dynamic>> videos = [];
  final link = TextEditingController();
  final restorePassword = TextEditingController();
  bool keepVideo = false;

  // Drive
  List<DriveFile> files = [];
  final selected = <DriveFile>{};
  final search = TextEditingController();

  bool get busy => job['running'] == true;

  @override
  void initState() {
    super.initState();
    load();
    timer = Timer.periodic(const Duration(milliseconds: 700), (_) => poll());
  }

  @override
  void dispose() {
    timer?.cancel();
    super.dispose();
  }

  Future<void> load() async {
    final f = await native.invokeMethod<String>('folder');
    final can = await native.invokeMethod<bool>('supportsUhd') ?? false;
    var list = <DriveFile>[];
    try {
      list = DriveFile.parse(await native.invokeMethod<String>('loadIndex'));
    } catch (e) {
      toast('Could not read the Drive list: $e');
    }
    await poll();
    if (!mounted) return;
    setState(() {
      folder = f ?? '';
      uhdSupported = can;
      files = list;
    });
  }

  Future<void> poll() async {
    final s = await native.invokeMapMethod<String, dynamic>('status');
    if (!mounted || s == null) return;
    if (s.toString() != job.toString()) setState(() => job = s);
  }

  void toast(String text) {
    if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<T?> call<T>(String method, [Map<String, dynamic>? args]) async {
    try {
      return await native.invokeMethod<T>(method, args);
    } on PlatformException catch (e) {
      toast(e.message ?? e.code);
      return null;
    }
  }

  Future<void> start(String method, Map<String, dynamic> args) async {
    FocusScope.of(context).unfocus();
    if (await call<bool>(method, args) == false) toast('Another job is still running');
    await poll();
  }

  Future<void> save() => call('saveIndex', {
        'json': jsonEncode({'files': files.map((f) => f.toJson()).toList()})
      });

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text(['File to video', 'Video to file', 'My Drive'][tab]),
        actions: [
          IconButton(tooltip: 'Save folder', icon: const Icon(Icons.folder_open), onPressed: busy ? null : chooseFolder),
          if (tab == 2)
            IconButton(tooltip: 'Import a saved list', icon: const Icon(Icons.upload_file), onPressed: importList),
        ],
      ),
      body: Column(children: [
        jobCard(),
        Expanded(child: [convertPage, restorePage, drivePage][tab]()),
      ]),
      floatingActionButton:
          tab == 2 ? FloatingActionButton.extended(onPressed: () => edit(null), icon: const Icon(Icons.add_link), label: const Text('Add')) : null,
      bottomNavigationBar: NavigationBar(
        selectedIndex: tab,
        onDestinationSelected: (i) => setState(() => tab = i),
        destinations: const [
          NavigationDestination(icon: Icon(Icons.movie_creation_outlined), label: 'Convert'),
          NavigationDestination(icon: Icon(Icons.restore_page_outlined), label: 'Restore'),
          NavigationDestination(icon: Icon(Icons.cloud_outlined), label: 'Drive'),
        ],
      ),
    );
  }

  Widget jobCard() {
    final stage = job['stage'] as String? ?? '';
    if (stage.isEmpty) return const SizedBox.shrink();
    final error = job['error'] as String?;
    final message = job['message'] as String? ?? '';
    final outputs = (job['outputs'] as List? ?? []).cast<Map>();
    final progress = (job['progress'] as num?)?.toDouble() ?? 0;
    return Card(
      margin: const EdgeInsets.fromLTRB(12, 4, 12, 4),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxHeight: 260),
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(12),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(stage, style: Theme.of(context).textTheme.titleMedium),
            if (busy) ...[
              const SizedBox(height: 8),
              LinearProgressIndicator(value: progress),
              Row(children: [
                Text('${(progress * 100).toStringAsFixed(0)}%'),
                const Spacer(),
                TextButton(onPressed: () => call('cancel'), child: const Text('Cancel')),
              ]),
            ],
            if (error != null) Text(error, style: TextStyle(color: Theme.of(context).colorScheme.error)),
            if (message.isNotEmpty && error == null) Text(message),
            for (final o in outputs)
              ListTile(
                dense: true,
                contentPadding: EdgeInsets.zero,
                title: Text(o['name'] as String),
                subtitle: Text('Saved in $folder'),
                trailing: IconButton(
                  icon: const Icon(Icons.share),
                  onPressed: () => call('share', {'uri': o['uri'], 'type': o['type']}),
                ),
              ),
          ]),
        ),
      ),
    );
  }

  Widget passwordField(TextEditingController c, String label) => TextField(
        controller: c,
        obscureText: true,
        decoration: InputDecoration(labelText: label, border: const OutlineInputBorder()),
      );

  Widget convertPage() => ListView(padding: const EdgeInsets.all(16), children: [
        OutlinedButton.icon(
          icon: const Icon(Icons.attach_file),
          label: const Text('Choose any file'),
          onPressed: () async {
            final f = await call<Map>('pickFile');
            if (f != null) setState(() => source = f.cast<String, dynamic>());
          },
        ),
        if (source != null)
          ListTile(title: Text(source!['name'] as String), subtitle: Text(sizeText(source!['size'] as num))),
        const SizedBox(height: 8),
        SegmentedButton<bool>(
          segments: [
            const ButtonSegment(value: false, label: Text('1080p (light)')),
            ButtonSegment(value: true, label: const Text('4K (faster per MB)'), enabled: uhdSupported),
          ],
          selected: {uhd},
          onSelectionChanged: (s) => setState(() => uhd = s.first),
        ),
        if (!uhdSupported) const Text('This phone cannot encode 4K.'),
        SwitchListTile(
          title: const Text('Gentle mode'),
          subtitle: const Text('Slower, keeps a weak phone responsive'),
          value: gentle,
          onChanged: (v) => setState(() => gentle = v),
        ),
        SwitchListTile(
          title: const Text('Check video after creating'),
          subtitle: const Text('Reads it back to confirm nothing was lost'),
          value: verify,
          onChanged: (v) => setState(() => verify = v),
        ),
        SwitchListTile(
          title: const Text('Long parts'),
          subtitle: const Text('Off: under 15 minutes per video. Turn on only if your YouTube account is verified'),
          value: longParts,
          onChanged: (v) => setState(() => longParts = v),
        ),
        passwordField(encodePassword, 'Password (optional, cannot be recovered)'),
        const SizedBox(height: 12),
        FilledButton.icon(
          icon: const Icon(Icons.play_arrow),
          label: const Text('Create video'),
          onPressed: source == null || busy
              ? null
              : () => start('encode', {
                    'uri': source!['uri'],
                    'uhd': uhd,
                    'longParts': longParts,
                    'gentle': gentle,
                    'verify': verify,
                    'password': encodePassword.text,
                  }),
        ),
        const SizedBox(height: 12),
        const Text('The video is much bigger than the file (roughly 12 times), so check free storage. '
            'Upload it from a computer or browser at full quality as Unlisted. '
            'YouTube can remove videos or accounts, so never keep your only copy here.'),
      ]);

  Widget restorePage() => ListView(padding: const EdgeInsets.all(16), children: [
        passwordField(restorePassword, 'Password (only if the file has one)'),
        const SizedBox(height: 16),
        Text('From video files', style: Theme.of(context).textTheme.titleMedium),
        OutlinedButton.icon(
          icon: const Icon(Icons.video_file),
          label: const Text('Choose video (select all parts)'),
          onPressed: () async {
            final v = await call<List>('pickVideos');
            if (v != null) setState(() => videos = v.map((e) => (e as Map).cast<String, dynamic>()).toList());
          },
        ),
        for (final v in videos) ListTile(dense: true, title: Text(v['name'] as String), subtitle: Text(sizeText(v['size'] as num))),
        FilledButton(
          onPressed: videos.isEmpty || busy
              ? null
              : () => start('restore', {'uris': videos.map((v) => v['uri']).toList(), 'password': restorePassword.text}),
          child: const Text('Restore file'),
        ),
        const Divider(height: 32),
        Text('From YouTube links', style: Theme.of(context).textTheme.titleMedium),
        const SizedBox(height: 8),
        TextField(
          controller: link,
          minLines: 1,
          maxLines: 6,
          keyboardType: TextInputType.multiline,
          decoration: const InputDecoration(labelText: 'One link per line (one per part)', border: OutlineInputBorder()),
          onChanged: (_) => setState(() {}),
        ),
        keepSwitch(),
        FilledButton(
          onPressed: lines(link.text).isEmpty || busy
              ? null
              : () => start('download', {
                    'files': [
                      {'name': 'link', 'links': lines(link.text)}
                    ],
                    'password': restorePassword.text,
                    'keepVideo': keepVideo,
                  }),
          child: const Text('Download and restore'),
        ),
      ]);

  Widget keepSwitch() => SwitchListTile(
        title: const Text('Keep the downloaded video too'),
        value: keepVideo,
        onChanged: (v) => setState(() => keepVideo = v),
      );

  List<String> lines(String text) => text.split(RegExp(r'\s+')).where((s) => s.isNotEmpty).toList();

  Widget drivePage() {
    final query = search.text.toLowerCase();
    final shown = files.where((f) => f.name.toLowerCase().contains(query)).toList();
    return Column(children: [
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 4),
        child: TextField(
          controller: search,
          decoration: const InputDecoration(prefixIcon: Icon(Icons.search), hintText: 'Search my files'),
          onChanged: (_) => setState(() {}),
        ),
      ),
      Expanded(
        child: shown.isEmpty
            ? const Center(child: Padding(padding: EdgeInsets.all(24), child: Text('Upload a video to YouTube, then tap Add and paste its link.', textAlign: TextAlign.center)))
            : ListView.builder(
                padding: const EdgeInsets.only(bottom: 90),
                itemCount: shown.length,
                itemBuilder: (_, i) {
                  final f = shown[i];
                  return CheckboxListTile(
                    controlAffinity: ListTileControlAffinity.leading,
                    value: selected.contains(f),
                    onChanged: (v) => setState(() => v == true ? selected.add(f) : selected.remove(f)),
                    title: Text(f.name),
                    subtitle: Text(f.links.length == 1 ? f.links.first : '${f.links.length} parts', maxLines: 1, overflow: TextOverflow.ellipsis),
                    secondary: PopupMenuButton<String>(
                      onSelected: (a) => a == 'edit' ? edit(f) : remove(f),
                      itemBuilder: (_) => const [
                        PopupMenuItem(value: 'edit', child: Text('Rename or edit links')),
                        PopupMenuItem(value: 'remove', child: Text('Remove from list')),
                      ],
                    ),
                  );
                },
              ),
      ),
      if (selected.isNotEmpty)
        Material(
          elevation: 4,
          child: Padding(
            padding: const EdgeInsets.fromLTRB(12, 0, 120, 8),
            child: Column(children: [
              keepSwitch(),
              passwordField(restorePassword, 'Password (if protected)'),
              const SizedBox(height: 8),
              FilledButton.icon(
                icon: const Icon(Icons.download),
                label: Text('Download ${selected.length}'),
                onPressed: busy
                    ? null
                    : () => start('download', {
                          'files': selected.map((f) => {'name': f.name, 'links': f.links}).toList(),
                          'password': restorePassword.text,
                          'keepVideo': keepVideo,
                        }),
              ),
            ]),
          ),
        ),
    ]);
  }

  Future<void> edit(DriveFile? file) async {
    final result = await showDialog<DriveFile>(context: context, builder: (_) => EditDialog(file: file));
    if (result == null) return;
    setState(() {
      if (file == null) {
        files.insert(0, result);
      } else {
        file.name = result.name;
        file.links = result.links;
      }
    });
    await save();
  }

  Future<void> remove(DriveFile f) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('Remove from list?'),
        content: Text('${f.name}\n\nThe video stays on YouTube.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('Cancel')),
          TextButton(onPressed: () => Navigator.pop(c, true), child: const Text('Remove')),
        ],
      ),
    );
    if (ok != true) return;
    setState(() {
      files.remove(f);
      selected.remove(f);
    });
    await save();
  }

  Future<void> importList() async {
    final text = await call<String>('importIndex');
    if (text == null) return;
    try {
      final incoming = DriveFile.parse(text);
      final known = files.map((f) => f.links.join()).toSet();
      final fresh = incoming.where((f) => !known.contains(f.links.join())).toList();
      setState(() => files.addAll(fresh));
      await save();
      toast('Imported ${fresh.length} files');
    } catch (_) {
      toast('That is not a YouTube Drive list');
    }
  }

  Future<void> chooseFolder() async {
    final choice = await showModalBottomSheet<String>(
      context: context,
      builder: (c) => SafeArea(
        child: Column(mainAxisSize: MainAxisSize.min, children: [
          ListTile(title: const Text('Files are saved in'), subtitle: Text(folder)),
          ListTile(leading: const Icon(Icons.download), title: const Text('Downloads/YouTubeDrive'), onTap: () => Navigator.pop(c, 'useDownloads')),
          ListTile(leading: const Icon(Icons.create_new_folder), title: const Text('Choose another folder'), onTap: () => Navigator.pop(c, 'pickFolder')),
        ]),
      ),
    );
    if (choice == null) return;
    final label = await call<String>(choice);
    if (label == null || !mounted) return;
    setState(() => folder = label);
    if (files.isNotEmpty) await save();
  }
}

class EditDialog extends StatefulWidget {
  const EditDialog({super.key, this.file});
  final DriveFile? file;
  @override
  State<EditDialog> createState() => _EditDialogState();
}

class _EditDialogState extends State<EditDialog> {
  late final name = TextEditingController(text: widget.file?.name ?? '');
  late final links = TextEditingController(text: widget.file?.links.join('\n') ?? '');
  String? problem;

  Future<void> suggestName(String text) async {
    final first = text.trim().split(RegExp(r'\s+')).first;
    if (name.text.isNotEmpty || !first.startsWith('https://')) return;
    final title = await native.invokeMethod<String>('title', {'url': first});
    if (mounted && title != null && name.text.isEmpty) name.text = title;
  }

  void done() {
    final list = links.text.split(RegExp(r'\s+')).where((s) => s.isNotEmpty).toList();
    final valid = RegExp(r'^https://([\w-]+\.)*(youtube\.com|youtu\.be)/');
    if (name.text.trim().isEmpty || list.isEmpty || !list.every(valid.hasMatch)) {
      setState(() => problem = 'Enter a name and full https:// YouTube links');
      return;
    }
    Navigator.pop(context, DriveFile(name.text.trim(), list, widget.file?.added ?? DateTime.now().millisecondsSinceEpoch));
  }

  @override
  Widget build(BuildContext context) => AlertDialog(
        title: Text(widget.file == null ? 'Add to Drive' : 'Edit'),
        content: SingleChildScrollView(
          child: Column(mainAxisSize: MainAxisSize.min, children: [
            TextField(
              controller: links,
              minLines: 1,
              maxLines: 6,
              keyboardType: TextInputType.multiline,
              decoration: const InputDecoration(labelText: 'YouTube links, one per part'),
              onChanged: suggestName,
            ),
            TextField(controller: name, decoration: const InputDecoration(labelText: 'Name')),
            if (problem != null) Text(problem!, style: TextStyle(color: Theme.of(context).colorScheme.error)),
          ]),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context), child: const Text('Cancel')),
          FilledButton(onPressed: done, child: const Text('Save')),
        ],
      );
}
