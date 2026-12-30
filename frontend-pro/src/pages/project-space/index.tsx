import {
  EyeOutlined,
  PlusOutlined,
  SyncOutlined,
} from '@ant-design/icons';
import { history, useParams } from '@umijs/max';
import { Button, message, Spin } from 'antd';
import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  type ProjectSpaceFact,
  type ProjectSpaceItem,
  projectSpaceApi,
  type SpaceOverviewResult,
} from '@/services/superwork/projectSpaceApi';
import ContextPreviewModal from './ContextPreviewModal';
import SpaceFactsTab from './SpaceFactsTab';
import SpaceFilesTab from './SpaceFilesTab';
import SpaceOverviewTab from './SpaceOverviewTab';
import SpaceReposAndMembersTab from './SpaceReposAndMembersTab';
import styles from './style.less';

type SpaceTabKey = 'overview' | 'facts' | 'files' | 'repos' | 'members';

const TAB_ITEMS: { key: SpaceTabKey; label: string }[] = [
  { key: 'overview', label: '空间总览' },
  { key: 'facts', label: '项目事实' },
  { key: 'files', label: '文件库' },
  { key: 'repos', label: '代码仓' },
  { key: 'members', label: '团队与权限' },
];

const ProjectSpacePage: React.FC = () => {
  const params = useParams<{ projectId?: string }>();
  const urlProjectId = params.projectId ? Number(params.projectId) : null;

  const [projectsLoading, setProjectsLoading] = useState(true);
  const [projects, setProjects] = useState<ProjectSpaceItem[]>([]);
  const [selectedProjectId, setSelectedProjectId] = useState<number | null>(
    urlProjectId && Number.isFinite(urlProjectId) ? urlProjectId : null,
  );
  const [activeTab, setActiveTab] = useState<SpaceTabKey>('overview');

  const [overviewLoading, setOverviewLoading] = useState(false);
  const [overview, setOverview] = useState<SpaceOverviewResult | null>(null);
  const [previewOpen, setPreviewOpen] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [composeSignal, setComposeSignal] = useState(0);
  const [externalFact, setExternalFact] = useState<ProjectSpaceFact | null>(
    null,
  );

  const loadProjects = useCallback(
    (signal?: AbortSignal) => {
      setProjectsLoading(true);
      projectSpaceApi
        .listProjects(signal)
        .then((list) => {
          if (signal?.aborted) return;
          const items = list || [];
          setProjects(items);
          setSelectedProjectId((prev) => {
            if (
              urlProjectId &&
              items.some((item) => item.id === urlProjectId)
            ) {
              return urlProjectId;
            }
            if (prev && items.some((item) => item.id === prev)) {
              return prev;
            }
            return items[0]?.id ?? null;
          });
        })
        .catch((err) => {
          if (!signal?.aborted) {
            message.error(
              err instanceof Error ? err.message : '加载项目空间列表失败',
            );
          }
        })
        .finally(() => {
          if (!signal?.aborted) setProjectsLoading(false);
        });
    },
    [urlProjectId],
  );

  useEffect(() => {
    const controller = new AbortController();
    loadProjects(controller.signal);
    return () => controller.abort();
  }, [loadProjects]);

  const loadOverview = useCallback(
    (pid: number, signal?: AbortSignal) => {
      setOverviewLoading(true);
      projectSpaceApi
        .getOverview(pid, signal)
        .then((res) => {
          if (!signal?.aborted) setOverview(res);
        })
        .catch((err) => {
          if (!signal?.aborted) {
            message.error(
              err instanceof Error ? err.message : '加载项目总览失败',
            );
          }
        })
        .finally(() => {
          if (!signal?.aborted) setOverviewLoading(false);
        });
    },
    [],
  );

  useEffect(() => {
    if (!selectedProjectId) {
      setOverview(null);
      return;
    }
    const controller = new AbortController();
    loadOverview(selectedProjectId, controller.signal);
    return () => controller.abort();
  }, [selectedProjectId, loadOverview]);

  const currentProject = useMemo(
    () =>
      overview?.project && overview.project.id === selectedProjectId
        ? overview.project
        : projects.find((p) => p.id === selectedProjectId) || null,
    [overview, projects, selectedProjectId],
  );

  const handleSelectProject = (pid: number) => {
    setSelectedProjectId(pid);
    setExternalFact(null);
    history.replace(`/project-space/${pid}`);
  };

  const handleSync = async () => {
    if (!selectedProjectId) return;
    setSyncing(true);
    try {
      const res = await projectSpaceApi.syncProject(selectedProjectId);
      message.success(`增量同步完成，更新 ${res.changedCount} 条事实`);
      loadOverview(selectedProjectId);
      loadProjects();
    } catch (err) {
      message.error(err instanceof Error ? err.message : '增量同步失败');
    } finally {
      setSyncing(false);
    }
  };

  const handleRefreshCurrent = () => {
    if (selectedProjectId) {
      loadOverview(selectedProjectId);
    }
    loadProjects();
  };

  return (
    <div className={styles.projectSpacePage}>
      <div className={styles.layout}>
        <aside className={styles.sidebar} aria-label="可访问项目空间">
          <div className={styles.sidebarHeader}>
            <span className={styles.sidebarTitle}>
              项目空间（{projects.length}）
            </span>
          </div>
          <Spin spinning={projectsLoading}>
            {projects.length === 0 && !projectsLoading ? (
              <div className={styles.emptyHint} style={{ padding: '12px 8px' }}>
                暂无可访问的项目空间
              </div>
            ) : (
              <div className={styles.projectList}>
                {projects.map((item) => {
                  const active = item.id === selectedProjectId;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      className={`${styles.projectItem} ${active ? styles.projectItemActive : ''}`}
                      onClick={() => handleSelectProject(item.id)}
                    >
                      <div className={styles.projectItemTop}>
                        <span className={styles.projectItemName}>
                          {item.name}
                        </span>
                        {item.artifactInReviewCount > 0 && (
                          <span
                            className={`${styles.dot} ${styles.dotPending}`}
                            title={`${item.artifactInReviewCount} 份待评审制品`}
                          />
                        )}
                      </div>
                      <div className={styles.projectItemMeta}>
                        <span>事实 {item.factCount}</span>
                        <span>7日 +{item.factCount7d}</span>
                        <span>文件 {item.fileCount}</span>
                      </div>
                    </button>
                  );
                })}
              </div>
            )}
          </Spin>
        </aside>

        <main className={styles.main}>
          {currentProject ? (
            <>
              <section className={styles.card}>
                <div className={styles.headerRow}>
                  <div>
                    <h1 className={styles.headerTitle}>
                      {currentProject.name}
                    </h1>
                    <div className={styles.headerSub}>
                      {currentProject.code && (
                        <span>编码：{currentProject.code}</span>
                      )}
                      {currentProject.managerName && (
                        <span>负责人：{currentProject.managerName}</span>
                      )}
                      {currentProject.description && (
                        <span>{currentProject.description}</span>
                      )}
                    </div>
                  </div>
                  <div className={styles.actions}>
                    <Button
                      icon={<EyeOutlined />}
                      onClick={() => setPreviewOpen(true)}
                    >
                      AI 可见上下文预览
                    </Button>
                    {currentProject.canWrite && (
                      <>
                        <Button
                          icon={<SyncOutlined />}
                          loading={syncing}
                          onClick={handleSync}
                        >
                          立即增量同步
                        </Button>
                        <Button
                          type="primary"
                          icon={<PlusOutlined />}
                          onClick={() => {
                            setActiveTab('facts');
                            setComposeSignal((n) => n + 1);
                          }}
                        >
                          补充事实/文件
                        </Button>
                      </>
                    )}
                  </div>
                </div>

                <div className={styles.segmentBar} role="tablist">
                  {TAB_ITEMS.map((tab) => (
                    <button
                      key={tab.key}
                      type="button"
                      role="tab"
                      aria-selected={activeTab === tab.key}
                      className={`${styles.segmentBtn} ${activeTab === tab.key ? styles.segmentBtnActive : ''}`}
                      onClick={() => setActiveTab(tab.key)}
                    >
                      {tab.label}
                    </button>
                  ))}
                </div>
              </section>

              {activeTab === 'overview' && (
                <SpaceOverviewTab
                  overview={overview}
                  loading={overviewLoading}
                  onJumpFacts={() => setActiveTab('facts')}
                  onSelectFact={(fact) => {
                    setExternalFact(fact);
                    setActiveTab('facts');
                  }}
                />
              )}

              {activeTab === 'facts' && (
                <SpaceFactsTab
                  projectId={currentProject.id}
                  canWrite={currentProject.canWrite}
                  externalSelectedFact={externalFact}
                  onClearExternalFact={() => setExternalFact(null)}
                  composeSignal={composeSignal}
                  onMutated={handleRefreshCurrent}
                />
              )}

              {activeTab === 'files' && (
                <SpaceFilesTab
                  projectId={currentProject.id}
                  canWrite={currentProject.canWrite}
                  onMutated={handleRefreshCurrent}
                />
              )}

              {activeTab === 'repos' && (
                <SpaceReposAndMembersTab
                  mode="repos"
                  projectId={currentProject.id}
                  managerId={currentProject.managerId}
                  canManageRepos={currentProject.canManageRepos}
                  members={overview?.members || []}
                  onMutated={handleRefreshCurrent}
                />
              )}

              {activeTab === 'members' && (
                <SpaceReposAndMembersTab
                  mode="members"
                  projectId={currentProject.id}
                  managerId={currentProject.managerId}
                  canManageRepos={currentProject.canManageRepos}
                  members={overview?.members || []}
                />
              )}
            </>
          ) : (
            <div className={styles.card}>
              <div className={styles.emptyHint}>
                {projectsLoading
                  ? '正在加载项目空间...'
                  : '请先从左侧选择一个项目空间'}
              </div>
            </div>
          )}
        </main>
      </div>

      <ContextPreviewModal
        open={previewOpen}
        projectId={currentProject?.id ?? null}
        projectName={currentProject?.name}
        onClose={() => setPreviewOpen(false)}
      />
    </div>
  );
};

export default ProjectSpacePage;
