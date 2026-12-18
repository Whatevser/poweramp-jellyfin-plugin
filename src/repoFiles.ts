import workflowBuildYml from '../.github/workflows/build.yml?raw';
import manifestJson from '../manifest.json?raw';
import readmeMd from '../README.md?raw';

export type RepoCategory = 'jellyfin' | 'android' | 'ci';

export interface RepoFile {
  path: string;
  category: RepoCategory;
  language: string;
  content: string;
  lines: number;
  bytes: number;
}

const jellyfinModules = import.meta.glob('/jellyfin-plugin/**/*', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;

const androidModules = import.meta.glob('/android-app/**/*', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;

function detectLanguage(path: string): string {
  const ext = path.split('.').pop()?.toLowerCase() ?? '';
  switch (ext) {
    case 'cs':
      return 'C#';
    case 'csproj':
    case 'xml':
      return 'XML';
    case 'kt':
    case 'kts':
      return 'Kotlin';
    case 'html':
      return 'HTML';
    case 'yml':
    case 'yaml':
      return 'YAML';
    case 'json':
      return 'JSON';
    case 'md':
      return 'Markdown';
    case 'properties':
    case 'pro':
      return 'Config';
    default:
      return 'Text';
  }
}

function makeFile(rawPath: string, category: RepoCategory, content: string): RepoFile {
  const path = rawPath.replace(/^\/+/, '');
  const lines = content.split(/\r?\n/).length;
  const bytes = new TextEncoder().encode(content).length;
  return {
    path,
    category,
    language: detectLanguage(path),
    content,
    lines,
    bytes,
  };
}

export const REPO_FILES: RepoFile[] = [
  makeFile('.github/workflows/build.yml', 'ci', workflowBuildYml),
  makeFile('manifest.json', 'ci', manifestJson),
  makeFile('README.md', 'ci', readmeMd),
  ...Object.entries(jellyfinModules).map(([p, c]) => makeFile(p, 'jellyfin', c)),
  ...Object.entries(androidModules).map(([p, c]) => makeFile(p, 'android', c)),
].sort((a, b) => a.path.localeCompare(b.path));

export function formatFileSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  return `${(bytes / 1024).toFixed(1)} KB`;
}
