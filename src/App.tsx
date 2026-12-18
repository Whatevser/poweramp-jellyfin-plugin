import { useMemo, useState } from 'react';
import JSZip from 'jszip';
import {
  Check,
  Copy,
  Download,
  FileCode2,
  FolderOpen,
  Search,
} from 'lucide-react';
import { REPO_FILES, RepoCategory, RepoFile, formatFileSize } from './repoFiles';

type ActiveTab = 'overview' | 'explorer' | 'protocol' | 'actions';
type ProtocolMode = 'plugin' | 'standard';

const CATEGORY_LABELS: Record<'all' | RepoCategory, string> = {
  all: 'All Files',
  jellyfin: 'Jellyfin Plugin',
  android: 'Android Add-on',
  ci: 'CI & Manifest',
};

export default function App() {
  const [activeTab, setActiveTab] = useState<ActiveTab>('overview');
  const [categoryFilter, setCategoryFilter] = useState<'all' | RepoCategory>('all');
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedPath, setSelectedPath] = useState<string>(
    REPO_FILES.find((f) => f.path.endsWith('PowerfinController.cs'))?.path ?? REPO_FILES[0]?.path ?? ''
  );
  const [protocolMode, setProtocolMode] = useState<ProtocolMode>('plugin');
  const [githubSlug, setGithubSlug] = useState('');
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [isZipping, setIsZipping] = useState(false);

  const stats = useMemo(() => {
    const jellyfin = REPO_FILES.filter((f) => f.category === 'jellyfin');
    const android = REPO_FILES.filter((f) => f.category === 'android');
    const ci = REPO_FILES.filter((f) => f.category === 'ci');
    const totalLines = REPO_FILES.reduce((sum, f) => sum + f.lines, 0);
    const totalBytes = REPO_FILES.reduce((sum, f) => sum + f.bytes, 0);
    return {
      totalFiles: REPO_FILES.length,
      jellyfinFiles: jellyfin.length,
      androidFiles: android.length,
      ciFiles: ci.length,
      totalLines,
      totalBytes,
    };
  }, []);

  const filteredFiles = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return REPO_FILES.filter((file) => {
      if (categoryFilter !== 'all' && file.category !== categoryFilter) return false;
      if (!q) return true;
      return (
        file.path.toLowerCase().includes(q) ||
        file.language.toLowerCase().includes(q) ||
        file.content.toLowerCase().includes(q)
      );
    });
  }, [categoryFilter, searchQuery]);

  const activeFile: RepoFile | undefined = useMemo(() => {
    return (
      filteredFiles.find((f) => f.path === selectedPath) ??
      REPO_FILES.find((f) => f.path === selectedPath) ??
      filteredFiles[0]
    );
  }, [filteredFiles, selectedPath]);

  const normalizedSlug = githubSlug.trim().replace(/^https?:\/\/github\.com\//i, '').replace(/\/+$/, '');
  const resolvedSlug = normalizedSlug || 'YOUR_USERNAME/powerfin';
  const manifestRawUrl = `https://raw.githubusercontent.com/${resolvedSlug}/main/manifest.json`;

  async function handleCopy(id: string, text: string) {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedId(id);
      window.setTimeout(() => setCopiedId((prev) => (prev === id ? null : prev)), 1800);
    } catch {
      // Clipboard blocked in restricted iframe contexts
    }
  }

  async function handleDownloadRepoZip() {
    setIsZipping(true);
    try {
      const zip = new JSZip();
      for (const file of REPO_FILES) {
        let content = file.content;
        if (file.path === 'manifest.json' && normalizedSlug) {
          content = content.replace('YOUR_USERNAME/YOUR_REPO', normalizedSlug);
        }
        zip.file(file.path, content);
      }
      const blob = await zip.generateAsync({ type: 'blob' });
      const url = URL.createObjectURL(blob);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = 'powerfin-monorepo.zip';
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
      URL.revokeObjectURL(url);
    } finally {
      setIsZipping(false);
    }
  }

  function handleDownloadSingleFile(file: RepoFile) {
    const blob = new Blob([file.content], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = file.path.split('/').pop() ?? 'file.txt';
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
    URL.revokeObjectURL(url);
  }

  function openInExplorer(path: string) {
    setSelectedPath(path);
    setCategoryFilter('all');
    setSearchQuery('');
    setActiveTab('explorer');
  }

  return (
    <div className="min-h-screen bg-slate-50 text-slate-900 flex flex-col">
      {/* Top Bar Contract: 3 zones, gap-8, single-line controls */}
      <header className="sticky top-0 z-30 bg-white border-b border-slate-200">
        <div className="max-w-7xl mx-auto px-6 h-16 flex items-center justify-between gap-8">
          <button
            type="button"
            onClick={() => setActiveTab('overview')}
            className="text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0 cursor-pointer"
          >
            Powerfin
          </button>

          <nav className="hidden md:flex items-center gap-6 text-sm font-medium">
            {(
              [
                ['overview', 'Overview'],
                ['explorer', 'Source Explorer'],
                ['protocol', 'Dual-Mode Protocol'],
                ['actions', 'GitHub Actions'],
              ] as [ActiveTab, string][]
            ).map(([tab, label]) => (
              <button
                key={tab}
                type="button"
                onClick={() => setActiveTab(tab)}
                className={`py-1 border-b-2 transition-colors whitespace-nowrap shrink-0 cursor-pointer ${
                  activeTab === tab
                    ? 'border-sky-600 text-slate-900'
                    : 'border-transparent text-slate-600 hover:text-slate-900'
                }`}
              >
                {label}
              </button>
            ))}
          </nav>

          <div className="flex items-center shrink-0">
            <button
              type="button"
              onClick={handleDownloadRepoZip}
              disabled={isZipping}
              className="inline-flex items-center gap-2 px-4 py-2 text-xs font-semibold text-white bg-sky-600 hover:bg-sky-700 disabled:opacity-60 rounded-lg transition-colors whitespace-nowrap shrink-0 cursor-pointer"
            >
              <Download className="w-3.5 h-3.5" />
              <span>{isZipping ? 'Packaging...' : 'Download Repo (.zip)'}</span>
            </button>
          </div>
        </div>

        {/* Mobile navigation row */}
        <div className="md:hidden border-t border-slate-100 px-4 py-2 flex items-center gap-4 overflow-x-auto text-xs font-medium">
          {(
            [
              ['overview', 'Overview'],
              ['explorer', 'Source Explorer'],
              ['protocol', 'Dual-Mode Protocol'],
              ['actions', 'GitHub Actions'],
            ] as [ActiveTab, string][]
          ).map(([tab, label]) => (
            <button
              key={tab}
              type="button"
              onClick={() => setActiveTab(tab)}
              className={`py-1 whitespace-nowrap shrink-0 ${
                activeTab === tab ? 'text-sky-700 font-semibold' : 'text-slate-600'
              }`}
            >
              {label}
            </button>
          ))}
        </div>
      </header>

      <main className="flex-1 max-w-7xl w-full mx-auto px-6 py-8">
        {activeTab === 'overview' && (
          <div className="space-y-8">
            <section className="max-w-3xl space-y-3">
              <p className="text-xs font-medium text-slate-500">
                Jellyfin 12.x (.NET 10) · Android 12+ (API 31–35) · Poweramp Track Provider · GitHub Actions CI
              </p>
              <h1 className="text-3xl sm:text-4xl font-bold tracking-tight text-slate-900 [text-wrap:balance]">
                Jellyfin server plugin and Android Poweramp add-on, ready for GitHub Actions.
              </h1>
              <p className="text-base text-slate-600 leading-relaxed">
                This repository contains both the optional Jellyfin 12.x companion plugin and the standalone Android 12+
                Poweramp Track Provider app. The Android app works with standard Jellyfin servers out of the box and
                automatically switches to Enhanced Mode when the Powerfin plugin is detected.
              </p>
            </section>

            {/* Flat single-elevation metrics strip */}
            <section className="grid grid-cols-2 lg:grid-cols-4 border border-slate-200 bg-white rounded-lg divide-y lg:divide-y-0 lg:divide-x divide-slate-200">
              <div className="p-5">
                <div className="text-xs text-slate-500">Repository Files</div>
                <div className="mt-1 text-2xl font-semibold font-mono tabular-nums text-slate-900">
                  {stats.totalFiles}
                </div>
                <div className="mt-1 text-xs text-slate-500 font-mono tabular-nums">
                  {stats.totalLines.toLocaleString()} lines · {formatFileSize(stats.totalBytes)}
                </div>
              </div>
              <div className="p-5">
                <div className="text-xs text-slate-500">Jellyfin Plugin Target</div>
                <div className="mt-1 text-2xl font-semibold font-mono tabular-nums text-slate-900">
                  12.4 / .NET 10
                </div>
                <div className="mt-1 text-xs text-slate-500 font-mono tabular-nums">
                  {stats.jellyfinFiles} source files
                </div>
              </div>
              <div className="p-5">
                <div className="text-xs text-slate-500">Android Add-on Target</div>
                <div className="mt-1 text-2xl font-semibold font-mono tabular-nums text-slate-900">
                  API 31–35
                </div>
                <div className="mt-1 text-xs text-slate-500 font-mono tabular-nums">
                  {stats.androidFiles} source files · Android 12+
                </div>
              </div>
              <div className="p-5">
                <div className="text-xs text-slate-500">CI Build Outputs</div>
                <div className="mt-1 text-2xl font-semibold font-mono tabular-nums text-slate-900">
                  ZIP + 2 APKs
                </div>
                <div className="mt-1 text-xs text-slate-500">
                  Auto-updates manifest.json on tag
                </div>
              </div>
            </section>

            {/* Two-column architectural summary */}
            <section className="grid grid-cols-1 lg:grid-cols-2 gap-6 items-stretch">
              <div className="bg-white border border-slate-200 rounded-lg p-6 flex flex-col justify-between space-y-4">
                <div className="space-y-3">
                  <div className="text-xs text-slate-500">Server Component · jellyfin-plugin/</div>
                  <h2 className="text-xl font-semibold text-slate-900">
                    Jellyfin 12.x Powerfin Bridge Plugin
                  </h2>
                  <p className="text-sm text-slate-600 leading-relaxed">
                    Runs directly inside Jellyfin using ASP.NET Core and Jellyfin&apos;s own authentication and bundled
                    ffmpeg—no sidecar container or extra ports needed.
                  </p>
                  <ul className="space-y-2 text-sm text-slate-700 pt-1">
                    <li>Delta sync endpoint (<code className="text-xs font-mono text-slate-800">/Powerfin/sync</code>) hooked to library change events</li>
                    <li>Byte-range audio serving via <code className="text-xs font-mono text-slate-800">PhysicalFile(..., enableRangeProcessing: true)</code></li>
                    <li>Scheduled task precomputing 100-bar Poweramp waveforms (<code className="text-xs font-mono text-slate-800">COLUMN_TRACK_WAVE</code>)</li>
                    <li>Optional deterministic Opus, AAC, or MP3 transcode cache with preserved tags</li>
                  </ul>
                </div>
                <div className="pt-2">
                  <button
                    type="button"
                    onClick={() => openInExplorer('jellyfin-plugin/Api/PowerfinController.cs')}
                    className="text-sm font-medium text-sky-700 hover:text-sky-800 cursor-pointer"
                  >
                    Inspect PowerfinController.cs →
                  </button>
                </div>
              </div>

              <div className="bg-white border border-slate-200 rounded-lg p-6 flex flex-col justify-between space-y-4">
                <div className="space-y-3">
                  <div className="text-xs text-slate-500">Mobile Component · android-app/</div>
                  <h2 className="text-xl font-semibold text-slate-900">
                    Android 12+ Poweramp Track Provider Add-on
                  </h2>
                  <p className="text-sm text-slate-600 leading-relaxed">
                    Exposes your Jellyfin catalog into Poweramp Music Folders with local-like metadata, deduplicated
                    offline album art, and an unlimited forever-cache that survives Android background killing.
                  </p>
                  <ul className="space-y-2 text-sm text-slate-700 pt-1">
                    <li>Auto-detects Powerfin plugin and falls back to standard Jellyfin 10.11/12.x REST APIs</li>
                    <li>Isolated <code className="text-xs font-mono text-slate-800">:provider</code> process backed by multi-process WAL SQLite</li>
                    <li>Cached songs open as direct kernel file descriptors (unkillable mid-playback)</li>
                    <li>Next-track pre-caching and scrobbling driven by Poweramp <code className="text-xs font-mono text-slate-800">TRACK_CHANGED</code></li>
                  </ul>
                </div>
                <div className="pt-2">
                  <button
                    type="button"
                    onClick={() =>
                      openInExplorer(
                        'android-app/app/src/main/java/com/powerfin/bridge/provider/PowerfinDocumentsProvider.kt'
                      )
                    }
                    className="text-sm font-medium text-sky-700 hover:text-sky-800 cursor-pointer"
                  >
                    Inspect PowerfinDocumentsProvider.kt →
                  </button>
                </div>
              </div>
            </section>

            {/* High-density file inventory table */}
            <section className="bg-white border border-slate-200 rounded-lg overflow-hidden">
              <div className="px-6 py-4 border-b border-slate-200 flex items-center justify-between gap-4">
                <div>
                  <h2 className="text-base font-semibold text-slate-900">Repository Inventory</h2>
                  <p className="text-xs text-slate-500 mt-0.5">
                    Click any file to inspect its full source in the Source Explorer.
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() => setActiveTab('explorer')}
                  className="text-xs font-medium text-sky-700 hover:text-sky-800 whitespace-nowrap shrink-0 cursor-pointer"
                >
                  Open Full Explorer →
                </button>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-left border-collapse">
                  <thead>
                    <tr className="border-b border-slate-200 bg-slate-50 text-xs font-medium text-slate-500">
                      <th className="py-2.5 px-6">File Path</th>
                      <th className="py-2.5 px-4">Module</th>
                      <th className="py-2.5 px-4">Language</th>
                      <th className="py-2.5 px-4 text-right">Lines</th>
                      <th className="py-2.5 px-6 text-right">Size</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100 text-sm">
                    {REPO_FILES.map((file) => (
                      <tr
                        key={file.path}
                        onClick={() => openInExplorer(file.path)}
                        className="hover:bg-slate-50 cursor-pointer transition-colors"
                      >
                        <td className="py-2.5 px-6 font-mono text-xs text-slate-800">{file.path}</td>
                        <td className="py-2.5 px-4 text-xs text-slate-600">{CATEGORY_LABELS[file.category]}</td>
                        <td className="py-2.5 px-4 text-xs text-slate-600">{file.language}</td>
                        <td className="py-2.5 px-4 text-xs font-mono tabular-nums text-right text-slate-600">
                          {file.lines}
                        </td>
                        <td className="py-2.5 px-6 text-xs font-mono tabular-nums text-right text-slate-600">
                          {formatFileSize(file.bytes)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </section>
          </div>
        )}

        {activeTab === 'explorer' && (
          <div className="bg-white border border-slate-200 rounded-lg overflow-hidden grid grid-cols-1 lg:grid-cols-[280px_1fr] min-h-[72vh]">
            {/* Left Sidebar */}
            <aside className="border-b lg:border-b-0 lg:border-r border-slate-200 flex flex-col">
              <div className="p-4 border-b border-slate-200 space-y-3">
                <div className="relative">
                  <Search className="w-3.5 h-3.5 text-slate-400 absolute left-3 top-1/2 -translate-y-1/2" />
                  <input
                    type="text"
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    placeholder="Filter files or code..."
                    className="w-full pl-8 pr-3 py-1.5 text-xs bg-slate-50 border border-slate-200 rounded-md focus:outline-none focus:border-sky-500"
                  />
                </div>
                <div className="grid grid-cols-2 gap-1 p-1 bg-slate-100 rounded-md">
                  {(['all', 'jellyfin', 'android', 'ci'] as const).map((cat) => (
                    <button
                      key={cat}
                      type="button"
                      onClick={() => setCategoryFilter(cat)}
                      className={`px-2 py-1 text-xs font-medium rounded transition-colors whitespace-nowrap truncate cursor-pointer ${
                        categoryFilter === cat
                          ? 'bg-white text-slate-900 shadow-xs'
                          : 'text-slate-600 hover:text-slate-900'
                      }`}
                    >
                      {CATEGORY_LABELS[cat]}
                    </button>
                  ))}
                </div>
              </div>

              <div className="flex-1 overflow-y-auto divide-y divide-slate-100">
                {filteredFiles.length === 0 ? (
                  <div className="p-6 text-center space-y-2">
                    <p className="text-xs text-slate-500">No files match &ldquo;{searchQuery}&rdquo;.</p>
                    <button
                      type="button"
                      onClick={() => {
                        setSearchQuery('');
                        setCategoryFilter('all');
                      }}
                      className="text-xs font-medium text-sky-700 hover:underline cursor-pointer"
                    >
                      Reset filters
                    </button>
                  </div>
                ) : (
                  filteredFiles.map((file) => {
                    const isSelected = activeFile?.path === file.path;
                    const shortName = file.path.split('/').pop() ?? file.path;
                    const dirPath = file.path.includes('/')
                      ? file.path.slice(0, file.path.lastIndexOf('/'))
                      : '';
                    return (
                      <button
                        key={file.path}
                        type="button"
                        onClick={() => setSelectedPath(file.path)}
                        className={`w-full text-left px-4 py-2.5 transition-colors cursor-pointer ${
                          isSelected ? 'bg-sky-50 text-sky-950' : 'hover:bg-slate-50 text-slate-700'
                        }`}
                      >
                        <div className="flex items-center gap-2">
                          <FileCode2
                            className={`w-3.5 h-3.5 shrink-0 ${
                              isSelected ? 'text-sky-600' : 'text-slate-400'
                            }`}
                          />
                          <span className="text-xs font-mono font-medium truncate">{shortName}</span>
                        </div>
                        {dirPath && (
                          <div className="mt-0.5 pl-5 text-[11px] font-mono text-slate-400 truncate">
                            {dirPath}
                          </div>
                        )}
                      </button>
                    );
                  })
                )}
              </div>
            </aside>

            {/* Code Viewer Pane */}
            <section className="flex flex-col min-w-0">
              {activeFile ? (
                <>
                  <div className="px-5 py-3 border-b border-slate-200 bg-slate-50 flex flex-wrap items-center justify-between gap-3">
                    <div className="min-w-0">
                      <div className="text-xs font-mono font-medium text-slate-900 truncate">
                        {activeFile.path}
                      </div>
                      <div className="text-[11px] text-slate-500 font-mono tabular-nums mt-0.5">
                        {activeFile.language} · {activeFile.lines} lines · {formatFileSize(activeFile.bytes)}
                      </div>
                    </div>
                    <div className="flex items-center gap-2 shrink-0">
                      <button
                        type="button"
                        onClick={() => handleCopy(activeFile.path, activeFile.content)}
                        className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-slate-700 bg-white border border-slate-200 hover:bg-slate-50 rounded-md transition-colors whitespace-nowrap cursor-pointer"
                      >
                        {copiedId === activeFile.path ? (
                          <>
                            <Check className="w-3.5 h-3.5 text-emerald-600" />
                            <span>Copied</span>
                          </>
                        ) : (
                          <>
                            <Copy className="w-3.5 h-3.5" />
                            <span>Copy</span>
                          </>
                        )}
                      </button>
                      <button
                        type="button"
                        onClick={() => handleDownloadSingleFile(activeFile)}
                        className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-medium text-slate-700 bg-white border border-slate-200 hover:bg-slate-50 rounded-md transition-colors whitespace-nowrap cursor-pointer"
                      >
                        <Download className="w-3.5 h-3.5" />
                        <span>Save File</span>
                      </button>
                    </div>
                  </div>
                  <div className="flex-1 overflow-auto bg-slate-950 text-slate-100 p-4">
                    <pre className="text-xs leading-6 font-mono">
                      <code>
                        {activeFile.content.split(/\r?\n/).map((line, idx) => (
                          <div key={idx} className="flex">
                            <span className="select-none w-10 pr-4 text-right text-slate-600 tabular-nums shrink-0">
                              {idx + 1}
                            </span>
                            <span className="whitespace-pre">{line}</span>
                          </div>
                        ))}
                      </code>
                    </pre>
                  </div>
                </>
              ) : (
                <div className="flex-1 flex flex-col items-center justify-center p-12 text-center text-slate-500">
                  <FolderOpen className="w-8 h-8 text-slate-300 mb-2" />
                  <p className="text-sm">Select a file from the left tree to inspect its source.</p>
                </div>
              )}
            </section>
          </div>
        )}

        {activeTab === 'protocol' && (
          <div className="space-y-8">
            <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4">
              <div>
                <h2 className="text-2xl font-bold tracking-tight text-slate-900">
                  Dual-Mode Jellyfin &amp; Anti-Kill Playback Architecture
                </h2>
                <p className="text-sm text-slate-600 mt-1">
                  Toggle modes to see the exact endpoints and data paths used by <code className="font-mono text-xs">JellyfinApiClient.kt</code>.
                </p>
              </div>
              <div className="inline-flex items-center p-1 bg-slate-200/70 rounded-lg self-start shrink-0">
                <button
                  type="button"
                  onClick={() => setProtocolMode('plugin')}
                  className={`px-3 py-1.5 text-xs font-medium rounded-md transition-colors whitespace-nowrap cursor-pointer ${
                    protocolMode === 'plugin'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  With Jellyfin Plugin
                </button>
                <button
                  type="button"
                  onClick={() => setProtocolMode('standard')}
                  className={`px-3 py-1.5 text-xs font-medium rounded-md transition-colors whitespace-nowrap cursor-pointer ${
                    protocolMode === 'standard'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  Without Plugin (Standard API)
                </button>
              </div>
            </div>

            <div className="bg-white border border-slate-200 rounded-lg overflow-hidden">
              <div className="px-6 py-4 border-b border-slate-200 bg-slate-50 text-xs text-slate-600">
                Active inspection mode:{' '}
                <span className="font-semibold text-slate-900">
                  {protocolMode === 'plugin'
                    ? 'Enhanced Mode (Auto-detected via HTTP 200 on GET /Powerfin/ping)'
                    : 'Standard Jellyfin 10.11 / 12.x Fallback (Automatic when /Powerfin/ping returns 404)'}
                </span>
              </div>
              <div className="overflow-x-auto">
                <table className="w-full text-left border-collapse">
                  <thead>
                    <tr className="border-b border-slate-200 text-xs font-medium text-slate-500">
                      <th className="py-3 px-6">Capability</th>
                      <th className="py-3 px-4">Endpoint Used</th>
                      <th className="py-3 px-6">Behavior</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-100 text-sm">
                    <tr>
                      <td className="py-3.5 px-6 font-medium text-slate-900">Library Sync</td>
                      <td className="py-3.5 px-4 font-mono text-xs text-slate-700">
                        {protocolMode === 'plugin'
                          ? 'GET /Powerfin/sync?since={iso8601}'
                          : 'GET /Users/{id}/Items?IncludeItemTypes=Audio&Recursive=true'}
                      </td>
                      <td className="py-3.5 px-6 text-slate-600">
                        {protocolMode === 'plugin'
                          ? 'Single compressed delta payload with modified tracks, waveforms, and deleted IDs.'
                          : 'Paginated 500-item scan with EnableTotalRecordCount=false; preserves existing local cache flags.'}
                      </td>
                    </tr>
                    <tr>
                      <td className="py-3.5 px-6 font-medium text-slate-900">Original Audio</td>
                      <td className="py-3.5 px-4 font-mono text-xs text-slate-700">
                        {protocolMode === 'plugin'
                          ? 'GET /Powerfin/audio/{id}?codec=original'
                          : 'GET /Items/{id}/Download'}
                      </td>
                      <td className="py-3.5 px-6 text-slate-600">
                        {protocolMode === 'plugin'
                          ? 'ASP.NET Core PhysicalFile with guaranteed Accept-Ranges: bytes and exact audio/* MIME.'
                          : 'Direct raw file download avoiding Jellyfin 10.11 /Audio/{id}/stream MIME & range bugs.'}
                      </td>
                    </tr>
                    <tr>
                      <td className="py-3.5 px-6 font-medium text-slate-900">Transcoded Cache</td>
                      <td className="py-3.5 px-4 font-mono text-xs text-slate-700">
                        {protocolMode === 'plugin'
                          ? 'GET /Powerfin/audio/{id}?codec=opus&bitrate=192'
                          : 'GET /Audio/{id}/universal?AudioCodec=opus&MaxStreamingBitrate=192000'}
                      </td>
                      <td className="py-3.5 px-6 text-slate-600">
                        {protocolMode === 'plugin'
                          ? 'Server transcodes once via ffmpeg into a deterministic, tag-complete cached file.'
                          : 'Standard Jellyfin universal HTTP stream downloaded completely into local forever-cache.'}
                      </td>
                    </tr>
                    <tr>
                      <td className="py-3.5 px-6 font-medium text-slate-900">Poweramp Waveform</td>
                      <td className="py-3.5 px-4 font-mono text-xs text-slate-700">
                        {protocolMode === 'plugin'
                          ? 'COLUMN_TRACK_WAVE (400-byte float32 peaks)'
                          : 'Empty byte[0] until locally cached'}
                      </td>
                      <td className="py-3.5 px-6 text-slate-600">
                        {protocolMode === 'plugin'
                          ? 'Real 100-bar seekbar renders in Poweramp even before a song is downloaded.'
                          : 'Disables remote pre-scan traffic; Poweramp builds native waveform once cached locally.'}
                      </td>
                    </tr>
                    <tr>
                      <td className="py-3.5 px-6 font-medium text-slate-900">Lyrics &amp; Scrobble</td>
                      <td className="py-3.5 px-4 font-mono text-xs text-slate-700">
                        {protocolMode === 'plugin'
                          ? 'GET /Powerfin/lyrics/{id} · POST /Powerfin/scrobble'
                          : 'GET /Audio/{id}/Lyrics · POST /Users/{uid}/PlayedItems/{id}'}
                      </td>
                      <td className="py-3.5 px-6 text-slate-600">
                        {protocolMode === 'plugin'
                          ? 'Reads sidecar .lrc/.txt files and writes play count + favorites straight to IUserDataManager.'
                          : 'Converts Jellyfin structured Lyrics JSON into .lrc format and records plays via standard API.'}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <section className="grid grid-cols-1 md:grid-cols-3 gap-6">
              <div className="bg-white border border-slate-200 rounded-lg p-5 space-y-2">
                <div className="text-xs font-mono text-slate-500">Tier 1 · Cached Tracks</div>
                <h3 className="text-base font-semibold text-slate-900">Direct Kernel File Descriptor</h3>
                <p className="text-sm text-slate-600 leading-relaxed">
                  Once saved in <code className="text-xs font-mono">getExternalFilesDir(&quot;audio_cache&quot;)</code>,
                  Poweramp receives <code className="text-xs font-mono">ParcelFileDescriptor.open(file)</code>. Even if
                  Android freezes or kills the provider process immediately, playback never interrupts.
                </p>
              </div>
              <div className="bg-white border border-slate-200 rounded-lg p-5 space-y-2">
                <div className="text-xs font-mono text-slate-500">Tier 2A · Default First Play</div>
                <h3 className="text-base font-semibold text-slate-900">Progressive Burst-Cache</h3>
                <p className="text-sm text-slate-600 leading-relaxed">
                  Downloads the full song at max line speed into a <code className="text-xs font-mono">.part</code> file
                  while serving Poweramp through <code className="text-xs font-mono">openProxyFileDescriptor</code>,
                  then atomically commits it to the forever-cache in 1–3 seconds.
                </p>
              </div>
              <div className="bg-white border border-slate-200 rounded-lg p-5 space-y-2">
                <div className="text-xs font-mono text-slate-500">Tier 2B · Strict OEM Phones</div>
                <h3 className="text-base font-semibold text-slate-900">Direct Stream + Parallel Cache</h3>
                <p className="text-sm text-slate-600 leading-relaxed">
                  Via <code className="text-xs font-mono">CALL_GET_URL</code>, Poweramp&apos;s own foreground audio
                  service streams HTTPS directly while <code className="text-xs font-mono">TrackDownloadWorker</code>{' '}
                  caches the current song and the next 2 tracks in the album.
                </p>
              </div>
            </section>
          </div>
        )}

        {activeTab === 'actions' && (
          <div className="space-y-8 max-w-4xl">
            <section className="space-y-2">
              <h2 className="text-2xl font-bold tracking-tight text-slate-900">
                Build Both Artifacts with GitHub Actions
              </h2>
              <p className="text-sm text-slate-600">
                No local Android Studio or .NET 10 SDK required. Push this repository to GitHub and Actions builds the
                Jellyfin 12.x plugin ZIP and Android 12+ APKs automatically.
              </p>
            </section>

            <section className="bg-white border border-slate-200 rounded-lg p-6 space-y-4">
              <h3 className="text-base font-semibold text-slate-900">
                01. Optional: Configure Your GitHub Repository Slug
              </h3>
              <p className="text-sm text-slate-600">
                Enter your target <code className="text-xs font-mono">username/repo</code> to pre-fill{' '}
                <code className="text-xs font-mono">manifest.json</code> inside your ZIP export and generate your
                Jellyfin Plugin Repository URL.
              </p>
              <div className="flex flex-col sm:flex-row gap-3">
                <input
                  type="text"
                  value={githubSlug}
                  onChange={(e) => setGithubSlug(e.target.value)}
                  placeholder="username/powerfin"
                  className="flex-1 px-3 py-2 text-sm font-mono bg-slate-50 border border-slate-200 rounded-md focus:outline-none focus:border-sky-500"
                />
                <button
                  type="button"
                  onClick={handleDownloadRepoZip}
                  disabled={isZipping}
                  className="inline-flex items-center justify-center gap-2 px-4 py-2 text-xs font-semibold text-white bg-sky-600 hover:bg-sky-700 rounded-md whitespace-nowrap shrink-0 cursor-pointer"
                >
                  <Download className="w-3.5 h-3.5" />
                  <span>Download Configured ZIP</span>
                </button>
              </div>

              <div className="pt-2 space-y-1.5">
                <div className="text-xs font-medium text-slate-500">
                  Jellyfin Dashboard → Plugins → Repositories URL
                </div>
                <div className="flex items-center justify-between gap-3 px-3 py-2 bg-slate-50 border border-slate-200 rounded-md">
                  <code className="text-xs font-mono text-slate-800 truncate">{manifestRawUrl}</code>
                  <button
                    type="button"
                    onClick={() => handleCopy('manifest-url', manifestRawUrl)}
                    className="text-xs font-medium text-sky-700 hover:text-sky-800 whitespace-nowrap shrink-0 cursor-pointer"
                  >
                    {copiedId === 'manifest-url' ? 'Copied' : 'Copy URL'}
                  </button>
                </div>
              </div>
            </section>

            <section className="bg-white border border-slate-200 rounded-lg p-6 space-y-4">
              <div className="flex items-center justify-between gap-4">
                <h3 className="text-base font-semibold text-slate-900">
                  02. Push &amp; Trigger Release Build
                </h3>
                <button
                  type="button"
                  onClick={() =>
                    handleCopy(
                      'git-cmds',
                      `unzip powerfin-monorepo.zip -d powerfin && cd powerfin\ngit init -b main\ngit add .\ngit commit -m "feat: initial Powerfin Jellyfin plugin and Android add-on"\ngit remote add origin https://github.com/${resolvedSlug}.git\ngit push -u origin main\ngit tag v1.0.0 && git push origin v1.0.0`
                    )
                  }
                  className="inline-flex items-center gap-1.5 text-xs font-medium text-sky-700 hover:text-sky-800 cursor-pointer"
                >
                  {copiedId === 'git-cmds' ? <Check className="w-3.5 h-3.5" /> : <Copy className="w-3.5 h-3.5" />}
                  <span>{copiedId === 'git-cmds' ? 'Copied' : 'Copy Commands'}</span>
                </button>
              </div>
              <pre className="p-4 bg-slate-950 text-slate-100 rounded-md text-xs font-mono leading-6 overflow-x-auto">
                <code>{`unzip powerfin-monorepo.zip -d powerfin && cd powerfin
git init -b main
git add .
git commit -m "feat: initial Powerfin Jellyfin plugin and Android add-on"
git remote add origin https://github.com/${resolvedSlug}.git
git push -u origin main
git tag v1.0.0 && git push origin v1.0.0`}</code>
              </pre>
              <p className="text-xs text-slate-500">
                Every push builds downloadable CI artifacts immediately. Pushing a <code className="font-mono">v*</code>{' '}
                tag publishes a GitHub Release with the Jellyfin ZIP + APKs and automatically writes the MD5 checksum
                and download URL into <code className="font-mono">manifest.json</code>.
              </p>
            </section>

            <section className="bg-white border border-slate-200 rounded-lg p-6 space-y-3">
              <h3 className="text-base font-semibold text-slate-900">
                03. Optional Android Release Signing Secrets
              </h3>
              <p className="text-sm text-slate-600">
                The workflow always outputs a ready-to-install Debug APK (<code className="text-xs font-mono">powerfin-android-debug-apk</code>).
                To sign Release APKs automatically, add these optional repository secrets in GitHub Settings → Secrets → Actions:
              </p>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 pt-1 text-xs font-mono text-slate-700">
                <div className="px-3 py-2 bg-slate-50 border border-slate-200 rounded-md">ANDROID_KEYSTORE_BASE64</div>
                <div className="px-3 py-2 bg-slate-50 border border-slate-200 rounded-md">ANDROID_KEYSTORE_PASSWORD</div>
                <div className="px-3 py-2 bg-slate-50 border border-slate-200 rounded-md">ANDROID_KEY_ALIAS</div>
                <div className="px-3 py-2 bg-slate-50 border border-slate-200 rounded-md">ANDROID_KEY_PASSWORD</div>
              </div>
            </section>
          </div>
        )}
      </main>
    </div>
  );
}
