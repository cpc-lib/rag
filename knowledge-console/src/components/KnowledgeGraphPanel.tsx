import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  App,
  Button,
  Card,
  Descriptions,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Space,
  Spin,
  Statistic,
  Tag,
  Typography,
} from 'antd';
import {
  ApartmentOutlined,
  DeleteOutlined,
  EditOutlined,
  PlusOutlined,
  ReloadOutlined,
  SearchOutlined,
} from '@ant-design/icons';
import * as echarts from 'echarts';
import { kgApi } from '../api/kg';
import type { KgEntity, KgEvidence, KgGraph, KgRelation, KgStats, KnowledgeBase } from '../api/types';

const TYPE_COLORS: Record<string, string> = {
  人物: '#5470c6',
  组织: '#91cc75',
  产品: '#fac858',
  系统: '#ee6666',
  概念: '#73c0de',
  文档: '#3ba272',
  事件: '#fc8452',
  指标: '#9a60b4',
  CONCEPT: '#73c0de',
};

function colorOf(type: string): string {
  return TYPE_COLORS[type] || '#5b8ff9';
}

/** 从切片正文提取用于原文定位的纯文本片段：去掉转义换行与 Markdown 标记，便于在预览页匹配 */
function locateSnippet(content?: string): string {
  return (content || '')
    .replace(/\\[nrt]/g, ' ')
    .replace(/[#>*`_~|!-]/g, ' ')
    .replace(/[[\]()]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 24);
}

interface Props {
  kb: KnowledgeBase;
}

export default function KnowledgeGraphPanel({ kb }: Props) {
  const { message } = App.useApp();
  const chartRef = useRef<HTMLDivElement | null>(null);
  const chartInst = useRef<echarts.ECharts | null>(null);

  const [stats, setStats] = useState<KgStats | null>(null);
  const [graph, setGraph] = useState<KgGraph>({ nodes: [], edges: [] });
  const [loading, setLoading] = useState(false);

  const [keyword, setKeyword] = useState('');
  const [entityType, setEntityType] = useState<string | undefined>(undefined);
  const [centerUid, setCenterUid] = useState<string | undefined>(undefined);
  const [limit, setLimit] = useState(100);

  const [selectedEntity, setSelectedEntity] = useState<KgEntity | null>(null);
  const [evidences, setEvidences] = useState<KgEvidence[]>([]);
  const [evLoading, setEvLoading] = useState(false);

  const [entityModalOpen, setEntityModalOpen] = useState(false);
  const [editingEntity, setEditingEntity] = useState<KgEntity | null>(null);
  const [relModalOpen, setRelModalOpen] = useState(false);
  const [entityForm] = Form.useForm();
  const [relForm] = Form.useForm();
  const [submitting, setSubmitting] = useState(false);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const s = await kgApi.stats(kb.id);
      setStats(s);
      if (s.neo4jAvailable) {
        const g = await kgApi.graph(kb.id, {
          keyword: keyword.trim() || undefined,
          entityType: entityType || undefined,
          centerUid,
          depth: centerUid ? 2 : 1,
          limit,
        });
        setGraph(g);
      } else {
        setGraph({ nodes: [], edges: [] });
      }
    } finally {
      setLoading(false);
    }
  }, [kb.id, keyword, entityType, centerUid, limit]);

  useEffect(() => {
    loadAll();
  }, [loadAll]);

  const openEntityDetail = useCallback(
    async (entity: KgEntity) => {
      setSelectedEntity(entity);
      setEvLoading(true);
      try {
        setEvidences(await kgApi.evidences(kb.id, entity.uid));
      } catch {
        setEvidences([]);
      } finally {
        setEvLoading(false);
      }
    },
    [kb.id],
  );

  // 渲染 ECharts 力导向图
  useEffect(() => {
    if (!chartRef.current) return;
    if (!chartInst.current) {
      chartInst.current = echarts.init(chartRef.current);
    }
    const inst = chartInst.current;
    const types = Array.from(new Set(graph.nodes.map((n) => n.entityType || 'CONCEPT')));
    const categories = types.map((t) => ({ name: t, itemStyle: { color: colorOf(t) } }));
    const nodeByUid = new Map(graph.nodes.map((n) => [n.uid, n]));

    inst.setOption({
      tooltip: {
        trigger: 'item',
        formatter: (params: { dataType?: string; data?: Record<string, unknown> }) => {
          if (params.dataType === 'node' && params.data) {
            const ent = nodeByUid.get(String(params.data.id));
            if (!ent) return '';
            const desc = ent.description ? `<br/><span style="color:#666">${ent.description.slice(0, 120)}</span>` : '';
            return `<b>${ent.name}</b> <span style="color:#1677ff">[${ent.entityType}]</span><br/>提及次数：${ent.mentionCount}${desc}`;
          }
          if (params.dataType === 'edge' && params.data) {
            return `${params.data.sourceName} <b>—(${params.data.relationType})→</b> ${params.data.targetName}${params.data.description ? `<br/>${params.data.description}` : ''}`;
          }
          return '';
        },
      },
      legend: {
        data: types,
        top: 8,
        left: 12,
        type: 'scroll',
      },
      series: [
        {
          type: 'graph',
          layout: 'force',
          roam: true,
          draggable: true,
          categories,
          force: {
            repulsion: 260,
            edgeLength: [80, 160],
            gravity: 0.08,
          },
          edgeSymbol: ['none', 'arrow'],
          edgeSymbolSize: [4, 9],
          emphasis: {
            focus: 'adjacency',
            lineStyle: { width: 3 },
          },
          label: {
            show: true,
            position: 'right',
            fontSize: 12,
            formatter: '{b}',
          },
          edgeLabel: {
            show: graph.edges.length <= 40,
            fontSize: 10,
            color: '#666',
            formatter: (p: { data?: { relationType?: string } }) => p.data?.relationType ?? '',
          },
          data: graph.nodes.map((n) => ({
            id: n.uid,
            name: n.name,
            category: types.indexOf(n.entityType || 'CONCEPT'),
            symbolSize: Math.min(44, Math.max(18, 16 + Math.sqrt(n.mentionCount || 1) * 6)),
            itemStyle: {
              borderColor: n.uid === centerUid ? '#1677ff' : '#fff',
              borderWidth: n.uid === centerUid ? 3 : 1.5,
            },
          })),
          links: graph.edges.map((e) => ({
            source: e.sourceUid,
            target: e.targetUid,
            sourceName: e.sourceName,
            targetName: e.targetName,
            relationType: e.relationType,
            description: e.description,
            lineStyle: {
              width: Math.min(4, Math.max(1, e.weight || 1)),
              curveness: 0.12,
              color: '#99a9bf',
            },
          })),
        },
      ],
    });

    inst.off('click');
    inst.on('click', (params) => {
      const data = params.data as { id?: string } | null | undefined;
      if (params.dataType === 'node' && data?.id) {
        const ent = nodeByUid.get(data.id);
        if (ent) openEntityDetail(ent);
      }
    });
    inst.off('dblclick');
    inst.on('dblclick', (params) => {
      const data = params.data as { id?: string } | null | undefined;
      if (params.dataType === 'node' && data?.id) {
        setCenterUid(data.id);
      }
    });

    const onResize = () => inst.resize();
    window.addEventListener('resize', onResize);
    return () => {
      window.removeEventListener('resize', onResize);
    };
  }, [graph, centerUid, openEntityDetail]);

  useEffect(() => {
    return () => {
      chartInst.current?.dispose();
      chartInst.current = null;
    };
  }, []);

  const entityTypes = useMemo(() => {
    const s = new Set<string>(['人物', '组织', '产品', '系统', '概念', '文档', '事件', '指标']);
    graph.nodes.forEach((n) => n.entityType && s.add(n.entityType));
    return Array.from(s);
  }, [graph.nodes]);

  const selectedRelations = useMemo(() => {
    if (!selectedEntity) return [];
    return graph.edges.filter(
      (e) => e.sourceUid === selectedEntity.uid || e.targetUid === selectedEntity.uid,
    );
  }, [graph.edges, selectedEntity]);

  const handleRebuild = async () => {
    const res = await kgApi.rebuild(kb.id);
    message.success(`已投递图谱重建任务（#${res.taskId}），后台异步执行中`);
    loadAll();
  };

  const openCreateEntity = () => {
    setEditingEntity(null);
    entityForm.resetFields();
    entityForm.setFieldsValue({ entityType: '概念' });
    setEntityModalOpen(true);
  };

  const openEditEntity = (ent: KgEntity) => {
    setEditingEntity(ent);
    entityForm.setFieldsValue({
      name: ent.name,
      entityType: ent.entityType,
      description: ent.description,
      aliases: ent.aliases,
    });
    setEntityModalOpen(true);
  };

  const submitEntity = async () => {
    const v = await entityForm.validateFields();
    setSubmitting(true);
    try {
      if (editingEntity) {
        const updated = await kgApi.updateEntity(kb.id, editingEntity.uid, v);
        message.success('实体已更新（标记为人工维护，重抽取不覆盖）');
        setSelectedEntity(updated);
      } else {
        await kgApi.createEntity(kb.id, v);
        message.success('实体已创建');
      }
      setEntityModalOpen(false);
      loadAll();
    } finally {
      setSubmitting(false);
    }
  };

  const handleDeleteEntity = async (uid: string) => {
    await kgApi.deleteEntity(kb.id, uid);
    message.success('实体已删除');
    setSelectedEntity(null);
    if (centerUid === uid) setCenterUid(undefined);
    loadAll();
  };

  const submitRelation = async () => {
    const v = await relForm.validateFields();
    setSubmitting(true);
    try {
      await kgApi.createRelation(kb.id, v);
      message.success('关系已添加');
      setRelModalOpen(false);
      relForm.resetFields();
      loadAll();
    } finally {
      setSubmitting(false);
    }
  };

  const handleDeleteRelation = async (uid: string) => {
    await kgApi.deleteRelation(kb.id, uid);
    message.success('关系已删除');
    loadAll();
  };

  return (
    <div>
      {!kb.kgEnabled && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 16 }}
          message="当前知识库尚未开启知识图谱"
          description="请前往「知识库管理 → 编辑」开启「启用知识图谱」开关，开启后新处理文档将自动异步抽取实体与关系，也可手动触发整库构建。"
        />
      )}
      {stats && !stats.neo4jAvailable && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message="知识图谱服务（Neo4j）暂不可用"
          description="请确认 Neo4j 容器已启动且 rag.neo4j 配置正确；期间问答检索自动降级为向量+关键词检索。"
        />
      )}

      <Space size={16} wrap style={{ marginBottom: 16, width: '100%' }}>
        <Card size="small" style={{ minWidth: 130 }}>
          <Statistic title="实体总数" value={stats?.entityCount ?? 0} />
        </Card>
        <Card size="small" style={{ minWidth: 130 }}>
          <Statistic title="关系总数" value={stats?.relationCount ?? 0} />
        </Card>
        <Card size="small" style={{ minWidth: 130 }}>
          <Statistic title="已抽取文档" value={stats?.readyDocs ?? 0} />
        </Card>
        <Card size="small" style={{ minWidth: 160 }}>
          <Statistic
            title="构建状态"
            value={stats?.kgStatus ?? 'IDLE'}
            valueStyle={{ fontSize: 18, color: stats?.kgStatus === 'BUILDING' ? '#1677ff' : '#389e0d' }}
          />
        </Card>
      </Space>

      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          flexWrap: 'wrap',
          gap: 8,
          marginBottom: 12,
        }}
      >
        <Space wrap>
          <Input
            placeholder="搜索实体名/别名"
            prefix={<SearchOutlined />}
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            onPressEnter={() => {
              setCenterUid(undefined);
              loadAll();
            }}
            style={{ width: 200 }}
            allowClear
          />
          <Select
            placeholder="全部类型"
            allowClear
            value={entityType}
            onChange={(v) => {
              setCenterUid(undefined);
              setEntityType(v);
            }}
            style={{ width: 130 }}
            options={entityTypes.map((t) => ({ label: t, value: t }))}
          />
          <Select
            value={limit}
            onChange={setLimit}
            style={{ width: 120 }}
            options={[
              { label: '最多 50 节点', value: 50 },
              { label: '最多 100 节点', value: 100 },
              { label: '最多 200 节点', value: 200 },
            ]}
          />
          {centerUid && (
            <Button size="small" onClick={() => setCenterUid(undefined)}>
              返回全图视图
            </Button>
          )}
          <Button icon={<ReloadOutlined />} loading={loading} onClick={loadAll}>
            刷新
          </Button>
        </Space>

        <Space wrap>
          <Button icon={<PlusOutlined />} onClick={openCreateEntity} disabled={!stats?.neo4jAvailable}>
            新增实体
          </Button>
          <Button
            icon={<ApartmentOutlined />}
            onClick={() => {
              relForm.resetFields();
              relForm.setFieldsValue({ weight: 1 });
              setRelModalOpen(true);
            }}
            disabled={!stats?.neo4jAvailable || graph.nodes.length < 2}
          >
            新增关系
          </Button>
          <Popconfirm
            title="确认重建当前知识库的知识图谱？"
            description="将对全部 READY 文档重新抽取实体与关系（人工维护节点保留）"
            onConfirm={handleRebuild}
          >
            <Button
              type="primary"
              disabled={!kb.kgEnabled || !stats?.neo4jAvailable || stats?.kgStatus === 'BUILDING'}
            >
              {stats?.kgStatus === 'BUILDING' ? '构建中…' : '重建图谱'}
            </Button>
          </Popconfirm>
        </Space>
      </div>

      <Card styles={{ body: { padding: 0 } }}>
        <Spin spinning={loading}>
          {graph.nodes.length === 0 ? (
            <div style={{ padding: '72px 0' }}>
              <Empty description="暂无知识图谱数据（点击节点查看详情，双击节点下钻 2 跳子图）" />
            </div>
          ) : (
            <div ref={chartRef} style={{ width: '100%', height: 540 }} />
          )}
        </Spin>
      </Card>

      <Drawer
        title={selectedEntity ? `实体详情：${selectedEntity.name}` : '实体详情'}
        open={!!selectedEntity}
        onClose={() => setSelectedEntity(null)}
        width={480}
        extra={
          selectedEntity && (
            <Space>
              <Button size="small" icon={<EditOutlined />} onClick={() => openEditEntity(selectedEntity)}>
                编辑
              </Button>
              <Popconfirm title="确认删除该实体及其关联关系？" onConfirm={() => handleDeleteEntity(selectedEntity.uid)}>
                <Button size="small" danger icon={<DeleteOutlined />}>
                  删除
                </Button>
              </Popconfirm>
            </Space>
          )
        }
      >
        {selectedEntity && (
          <Space direction="vertical" size={16} style={{ width: '100%' }}>
            <Descriptions column={1} size="small" bordered>
              <Descriptions.Item label="类型">
                <Tag color={colorOf(selectedEntity.entityType)}>{selectedEntity.entityType}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="来源">
                {selectedEntity.source === 'MANUAL' ? (
                  <Tag color="purple">人工维护</Tag>
                ) : (
                  <Tag color="blue">自动抽取</Tag>
                )}
              </Descriptions.Item>
              <Descriptions.Item label="提及次数">{selectedEntity.mentionCount}</Descriptions.Item>
              <Descriptions.Item label="别名">
                {selectedEntity.aliases?.length ? selectedEntity.aliases.join('、') : '-'}
              </Descriptions.Item>
              <Descriptions.Item label="描述">{selectedEntity.description || '-'}</Descriptions.Item>
            </Descriptions>

            <div>
              <Typography.Text strong>关联关系（{selectedRelations.length}）</Typography.Text>
              <Space direction="vertical" size={6} style={{ width: '100%', marginTop: 8 }}>
                {selectedRelations.length === 0 ? (
                  <Typography.Text type="secondary">当前视图下暂无直接关系</Typography.Text>
                ) : (
                  selectedRelations.map((r: KgRelation) => (
                    <Card key={r.uid} size="small" styles={{ body: { padding: '6px 10px' } }}>
                      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                        <span>
                          <b>{r.sourceName}</b> <Tag color="geekblue">{r.relationType}</Tag> <b>{r.targetName}</b>
                        </span>
                        <Popconfirm title="删除该关系？" onConfirm={() => handleDeleteRelation(r.uid)}>
                          <Button type="link" size="small" danger>
                            删除
                          </Button>
                        </Popconfirm>
                      </div>
                      {r.description && (
                        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                          {r.description}
                        </Typography.Text>
                      )}
                    </Card>
                  ))
                )}
              </Space>
            </div>

            <div>
              <Typography.Text strong>证据切片溯源（{evidences.length}）</Typography.Text>
              <Spin spinning={evLoading}>
                <Space direction="vertical" size={8} style={{ width: '100%', marginTop: 8 }}>
                  {evidences.length === 0 ? (
                    <Typography.Text type="secondary">暂无文档切片证据（可能为人工新增实体）</Typography.Text>
                  ) : (
                    evidences.map((ev) => (
                      <Card key={`${ev.documentId}-${ev.chunkId}`} size="small">
                        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                          <Typography.Text strong style={{ fontSize: 12 }}>
                            {ev.documentName} · 第 {ev.page + 1} 页
                          </Typography.Text>
                          <a
                            href={`/preview/${ev.documentId}?name=${encodeURIComponent(ev.documentName)}&page=${ev.page}&q=${encodeURIComponent(locateSnippet(ev.content))}`}
                            target="_blank"
                            rel="noreferrer"
                            style={{ fontSize: 12 }}
                          >
                            查看原文
                          </a>
                        </div>
                        {ev.excerpt && (
                          <div style={{ fontSize: 12, color: '#1677ff', marginTop: 4 }}>依据：{ev.excerpt}</div>
                        )}
                        <Typography.Paragraph
                          style={{ margin: '6px 0 0', fontSize: 12 }}
                          ellipsis={{ rows: 3, expandable: true, symbol: '展开' }}
                        >
                          {ev.content}
                        </Typography.Paragraph>
                      </Card>
                    ))
                  )}
                </Space>
              </Spin>
            </div>
          </Space>
        )}
      </Drawer>

      <Modal
        title={editingEntity ? '编辑图谱实体' : '新增图谱实体'}
        open={entityModalOpen}
        onOk={submitEntity}
        onCancel={() => setEntityModalOpen(false)}
        confirmLoading={submitting}
      >
        <Form form={entityForm} layout="vertical">
          <Form.Item name="name" label="实体名称" rules={[{ required: true, message: '请输入实体名称' }]}>
            <Input maxLength={128} />
          </Form.Item>
          <Form.Item name="entityType" label="实体类型">
            <Select
              showSearch
              options={entityTypes.map((t) => ({ label: t, value: t }))}
            />
          </Form.Item>
          <Form.Item name="aliases" label="别名（输入后回车添加）">
            <Select mode="tags" tokenSeparators={[',', '，']} placeholder="可选别名" />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} maxLength={2000} />
          </Form.Item>
        </Form>
      </Modal>

      <Modal
        title="新增实体关系"
        open={relModalOpen}
        onOk={submitRelation}
        onCancel={() => setRelModalOpen(false)}
        confirmLoading={submitting}
      >
        <Form form={relForm} layout="vertical">
          <Form.Item name="sourceUid" label="起点实体" rules={[{ required: true, message: '请选择起点实体' }]}>
            <Select
              showSearch
              optionFilterProp="label"
              options={graph.nodes.map((n) => ({ label: `${n.name} [${n.entityType}]`, value: n.uid }))}
            />
          </Form.Item>
          <Form.Item name="relationType" label="关系类型（谓词）" rules={[{ required: true, message: '请输入关系类型' }]}>
            <Input placeholder="例如：依赖、属于、负责、调用" maxLength={64} />
          </Form.Item>
          <Form.Item name="targetUid" label="终点实体" rules={[{ required: true, message: '请选择终点实体' }]}>
            <Select
              showSearch
              optionFilterProp="label"
              options={graph.nodes.map((n) => ({ label: `${n.name} [${n.entityType}]`, value: n.uid }))}
            />
          </Form.Item>
          <Form.Item name="description" label="关系说明">
            <Input.TextArea rows={2} maxLength={500} />
          </Form.Item>
          <Form.Item name="weight" label="权重">
            <InputNumber min={0.1} max={100} step={0.5} style={{ width: 140 }} />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
}
