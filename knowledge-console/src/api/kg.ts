import { http, unwrap } from './client';
import type { KgEntity, KgEntityPage, KgEvidence, KgGraph, KgRelation, KgStats, KgTaskView } from './types';

export const kgApi = {
  stats: (kbId: number) => unwrap<KgStats>(http.get(`/knowledge-bases/${kbId}/kg/stats`)),

  graph: (
    kbId: number,
    params: { keyword?: string; entityType?: string; centerUid?: string; depth?: number; limit?: number } = {},
  ) => unwrap<KgGraph>(http.get(`/knowledge-bases/${kbId}/kg/graph`, { params })),

  entities: (
    kbId: number,
    params: { keyword?: string; entityType?: string; page?: number; size?: number } = {},
  ) => unwrap<KgEntityPage>(http.get(`/knowledge-bases/${kbId}/kg/entities`, { params })),

  evidences: (kbId: number, uid: string) =>
    unwrap<KgEvidence[]>(http.get(`/knowledge-bases/${kbId}/kg/entities/evidences`, { params: { uid } })),

  createEntity: (
    kbId: number,
    body: { name: string; entityType?: string; description?: string; aliases?: string[] },
  ) => unwrap<KgEntity>(http.post(`/knowledge-bases/${kbId}/kg/entities`, body)),

  updateEntity: (
    kbId: number,
    uid: string,
    body: { name?: string; entityType?: string; description?: string; aliases?: string[] },
  ) => unwrap<KgEntity>(http.put(`/knowledge-bases/${kbId}/kg/entities`, body, { params: { uid } })),

  deleteEntity: (kbId: number, uid: string) =>
    unwrap<void>(http.delete(`/knowledge-bases/${kbId}/kg/entities`, { params: { uid } })),

  createRelation: (
    kbId: number,
    body: { sourceUid: string; targetUid: string; relationType: string; description?: string; weight?: number },
  ) => unwrap<KgRelation>(http.post(`/knowledge-bases/${kbId}/kg/relations`, body)),

  deleteRelation: (kbId: number, uid: string) =>
    unwrap<void>(http.delete(`/knowledge-bases/${kbId}/kg/relations`, { params: { uid } })),

  rebuild: (kbId: number) => unwrap<KgTaskView>(http.post(`/knowledge-bases/${kbId}/kg/rebuild`)),

  extractDocument: (kbId: number, docId: number) =>
    unwrap<KgTaskView>(http.post(`/knowledge-bases/${kbId}/kg/documents/${docId}/extract`)),
};
