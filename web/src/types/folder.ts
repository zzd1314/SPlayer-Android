import type { Track } from "@shared/types/player";

/** 文件夹树节点 */
export interface FolderNode {
  /** 目录显示名 */
  name: string;
  /** 完整目录路径 */
  path: string;
  /** 面向用户的展示路径（SAF 目录解码为可读路径；缺省时同 path） */
  displayPath?: string;
  children: FolderNode[];
  /** 自身及子目录下的全部曲目 */
  tracks: Track[];
}
