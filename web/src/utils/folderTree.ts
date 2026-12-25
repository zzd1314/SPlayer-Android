import type { Track } from "@shared/types/player";
import type { FolderNode } from "@/types/folder";

/**
 * 路径分隔归一化为正斜杠
 * @param p 路径
 * @returns 归一化后的路径
 */
const normalizePath = (p: string): string => p.replace(/\\/g, "/");

/**
 * 取目录名
 * @param p 路径
 * @returns 目录名
 */
const folderBasename = (p: string): string => {
  const norm = normalizePath(p).replace(/\/$/, "");
  const idx = norm.lastIndexOf("/");
  return idx >= 0 ? norm.slice(idx + 1) : norm;
};

/** 是否 SAF 文档 URI（Android content:// 路径） */
const isSafUri = (p: string): boolean => p.startsWith("content://");

/**
 * 取 SAF URI 中 /tree/ 后的原始（未解码）文档段
 * 注意 tree documentId 自身可能含 %2F（如 primary%3ADownload%2Fstest），
 * 必须先按原始 URI 截取单段再解码，否则子目录会被截断成 primary:Download
 */
const rawTreeSegment = (uri: string): string | null => {
  const index = uri.indexOf("/tree/");
  if (index < 0) return null;
  let rest = uri.slice(index + 6);
  const docIndex = rest.indexOf("/document");
  if (docIndex >= 0) rest = rest.slice(0, docIndex);
  const cut = rest.search(/[?#]/);
  if (cut >= 0) rest = rest.slice(0, cut);
  rest = rest.replace(/\/+$/, "");
  return rest || null;
};

/** 取 SAF tree URI 的 tree documentId（解码后，如 primary:Download/stest） */
const treeDocIdOf = (dir: string): string | null => {
  const raw = rawTreeSegment(dir);
  if (!raw) return null;
  try {
    return decodeURIComponent(raw) || null;
  } catch {
    return raw;
  }
};

/** 取 SAF document URI 的 documentId（解码后，如 primary:Music/a.flac） */
const docIdOf = (p: string): string | null => {
  try {
    const decoded = decodeURIComponent(p);
    const index = decoded.indexOf("/document/");
    if (index < 0) return null;
    const cut = decoded.slice(index + 10).search(/[?#]/);
    const raw = cut >= 0 ? decoded.slice(index + 10, index + 10 + cut) : decoded.slice(index + 10);
    return raw.replace(/\/+$/, "") || null;
  } catch {
    return null;
  }
};

/** 文件系统路径 → 存储卷与卷内相对路径（/storage/emulated/0/A/b → primary, A/b） */
const fsVolumeRel = (norm: string): { volume: string; rel: string } | null => {
  let m = /^\/storage\/emulated\/0(?:\/(.*))?$/.exec(norm);
  if (m) return { volume: "primary", rel: m[1] ?? "" };
  m = /^\/storage\/([^/]+)(?:\/(.*))?$/.exec(norm);
  if (m && m[1] !== "self") return { volume: m[1], rel: m[2] ?? "" };
  m = /^\/sdcard(?:\/(.*))?$/.exec(norm);
  if (m) return { volume: "primary", rel: m[1] ?? "" };
  return null;
};

/** 路径在存储卷内的相对路径（保持原始大小写）；桌面路径返回 null */
const volumeRelOf = (norm: string): string | null => {
  if (isSafUri(norm)) {
    const docId = docIdOf(norm) ?? treeDocIdOf(norm);
    if (!docId) return null;
    const colon = docId.indexOf(":");
    return (colon >= 0 ? docId.slice(colon + 1) : docId).replace(/^\/+/, "");
  }
  const vr = fsVolumeRel(norm);
  return vr ? vr.rel.replace(/^\/+/, "") : null;
};

/**
 * 扫描目录/曲目路径归一化为「卷:相对路径」小写键
 * 用于把 SAF URI（content://.../tree/primary%3ADownload%2Fstest）与
 * MediaStore 文件系统路径（/storage/emulated/0/Download/stest）匹配到同一物理位置。
 * 桌面路径无法归一化，返回 null。
 */
export const mediaKeyOf = (p: string): string | null => {
  const norm = normalizePath(p);
  if (isSafUri(norm)) {
    const docId = docIdOf(norm) ?? treeDocIdOf(norm);
    return docId ? docId.toLowerCase() : null;
  }
  const vr = fsVolumeRel(norm);
  return vr ? `${vr.volume}:${vr.rel}`.toLowerCase().replace(/\/+$/, "") : null;
};

/** SAF tree documentId → 卷内相对路径（primary:Download/stest → Download/stest） */
const safTreeRel = (treeDocId: string): string => {
  const colon = treeDocId.indexOf(":");
  return (colon >= 0 ? treeDocId.slice(colon + 1) : treeDocId).replace(/^\/+|\/+$/g, "");
};

/** SAF tree documentId → 可读的根目录名（primary:Download/stest → stest） */
const safTreeName = (treeDocId: string): string => {
  const rel = safTreeRel(treeDocId);
  const leaf = rel.split("/").filter(Boolean).pop();
  if (leaf) return leaf;
  const colon = treeDocId.indexOf(":");
  return colon >= 0 ? treeDocId.slice(0, colon) : treeDocId;
};

/** 扫描目录在树中的名称（SAF 取末级目录名，如 content://.../tree/primary%3ADownload%2Fstest → stest） */
export const safDirName = (dir: string): string => {
  const norm = normalizePath(dir);
  if (!isSafUri(norm)) return folderBasename(norm) || norm;
  const treeDocId = treeDocIdOf(norm);
  return treeDocId ? safTreeName(treeDocId) : norm;
};

/** SAF tree URI → 可读目录路径（Download/stest），非 SAF 原样返回 */
export const safDisplayDir = (dir: string): string => {
  const norm = normalizePath(dir);
  if (!isSafUri(norm)) return dir;
  const treeDocId = treeDocIdOf(norm);
  if (!treeDocId) return dir;
  const rel = safTreeRel(treeDocId);
  if (!rel) {
    const colon = treeDocId.indexOf(":");
    return colon >= 0 ? treeDocId.slice(0, colon) : treeDocId;
  }
  return rel;
};

/** 扫描根的匹配信息 */
interface RootInfo {
  node: FolderNode;
  scanDir: string;
  key: string | null;
}

/**
 * 把扁平的曲目列表按磁盘目录结构构建成森林
 * - 以 scanDirs 作为森林根（最长前缀匹配，SAF 与文件系统路径按存储卷归一化后匹配）
 * - 不在任何扫描根下的曲目挂到虚拟根 "/"
 * - SAF 目录按文档相对路径展示（primary:Music/sub/a.flac → Music/sub/a.flac）
 * - 每个 FolderNode 的 tracks 字段累积自身及子目录下的全部曲目
 * @param tracks 曲目列表
 * @param scanDirs 扫描目录列表
 * @returns 文件夹树
 */
export const buildFolderTree = (
  tracks: readonly Track[],
  scanDirs: readonly string[],
): FolderNode[] => {
  if (tracks.length === 0) return [];
  const roots = new Map<string, FolderNode>();
  const folderIndex = new Map<string, FolderNode>();

  const ensureFolder = (folderPath: string, name: string): FolderNode => {
    let node = folderIndex.get(folderPath);
    if (!node) {
      node = { name, path: folderPath, displayPath: folderPath, children: [], tracks: [] };
      folderIndex.set(folderPath, node);
    }
    return node;
  };

  // 预解析扫描根（懒挂到 roots：只有真的匹配到曲目才出现在树里）
  const rootInfos: RootInfo[] = scanDirs.map((dir) => {
    const scanDir = normalizePath(dir).replace(/\/+$/, "");
    const treeDocId = isSafUri(scanDir) ? treeDocIdOf(scanDir) : null;
    const name = safDirName(scanDir) || scanDir;
    const node = ensureFolder(scanDir, name);
    node.displayPath = treeDocId ? `/${safTreeRel(treeDocId)}` : scanDir;
    return { node, scanDir, key: mediaKeyOf(scanDir) };
  });

  const findRoot = (fullPath: string, trackKey: string | null): { info: RootInfo; relative: string } | null => {
    if (trackKey) {
      let matched: RootInfo | null = null;
      for (const info of rootInfos) {
        if (!info.key) continue;
        if (trackKey === info.key || trackKey.startsWith(`${info.key}/`)) {
          if (!matched || info.key.length > (matched.key?.length ?? 0)) matched = info;
        }
      }
      if (matched) {
        const suffix = trackKey.slice(matched.key!.length).replace(/^\/+/, "");
        const trackRel = volumeRelOf(fullPath);
        const rootRel = volumeRelOf(matched.scanDir);
        let relative = suffix;
        if (trackRel !== null && rootRel !== null) {
          const prefix = rootRel ? `${rootRel}/` : "";
          if (trackRel.toLowerCase().startsWith(prefix.toLowerCase())) {
            relative = trackRel.slice(prefix.length);
          }
        }
        return { info: matched, relative };
      }
    }
    // 桌面等无法归一化的路径：原始前缀匹配
    let best: RootInfo | null = null;
    for (const info of rootInfos) {
      if (info.key) continue;
      if (fullPath.startsWith(`${info.scanDir}/`)) {
        if (!best || info.scanDir.length > best.scanDir.length) best = info;
      }
    }
    if (best) return { info: best, relative: fullPath.slice(best.scanDir.length + 1) };
    return null;
  };

  for (const track of tracks) {
    // CUE 虚拟分轨的 path 是 cue://... 协议路径，按其真实容器文件路径归入磁盘目录
    const diskPath = track.cueAudioPath ?? track.path;
    if (!diskPath) continue;
    const fullPath = normalizePath(diskPath);
    if (fullPath.startsWith("cue://")) continue;
    const trackKey = mediaKeyOf(fullPath);
    const hit = findRoot(fullPath, trackKey);

    let rootNode: FolderNode;
    let relative: string;
    let displayBase: string;
    if (hit) {
      rootNode = hit.info.node;
      relative = hit.relative;
      displayBase = rootNode.displayPath ?? rootNode.path;
    } else {
      const virtualRoot = "/";
      rootNode = roots.get(virtualRoot) ?? ensureFolder(virtualRoot, virtualRoot);
      displayBase = "/";
      relative = fullPath.replace(/^\/+/, "");
    }
    if (!roots.has(rootNode.path)) roots.set(rootNode.path, rootNode);

    const segments = relative.split("/").filter(Boolean);
    // 最后一段是文件名，去掉后剩下的就是文件夹链
    segments.pop();

    let parent: FolderNode = rootNode;
    let cumulativePath = rootNode.path;
    let cumulativeDisplay = displayBase === "/" ? "/" : displayBase.replace(/\/+$/, "");
    for (const seg of segments) {
      cumulativePath = cumulativePath === "/" ? `/${seg}` : `${cumulativePath}/${seg}`;
      cumulativeDisplay = cumulativeDisplay === "/" ? `/${seg}` : `${cumulativeDisplay}/${seg}`;
      let child = parent.children.find((c) => c.path === cumulativePath);
      if (!child) {
        child = ensureFolder(cumulativePath, seg);
        child.displayPath = cumulativeDisplay;
        parent.children.push(child);
      }
      parent = child;
    }
    // 自下而上把曲目累计到所有祖先文件夹
    let cursor: FolderNode | undefined = parent;
    while (cursor) {
      cursor.tracks.push(track);
      if (cursor === rootNode) break;
      const cur = normalizePath(cursor.path);
      const parentPath = cur.slice(0, Math.max(0, cur.lastIndexOf("/")));
      cursor = folderIndex.get(parentPath);
    }
  }

  // 自然排序
  const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
  const sortChildren = (node: FolderNode): void => {
    node.children.sort((a, b) => collator.compare(a.name, b.name));
    for (const child of node.children) sortChildren(child);
  };
  const result = [...roots.values()];
  result.sort((a, b) => collator.compare(a.name, b.name));
  for (const root of result) sortChildren(root);
  return result;
};

/** 统计文件夹总数（递归） */
export const countFolders = (tree: readonly FolderNode[]): number => {
  let count = 0;
  const walk = (nodes: readonly FolderNode[]): void => {
    for (const node of nodes) {
      count++;
      walk(node.children);
    }
  };
  walk(tree);
  return count;
};