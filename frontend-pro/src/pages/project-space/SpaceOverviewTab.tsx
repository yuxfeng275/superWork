import { history } from '@umijs/max';
import { Alert, Button } from 'antd';
import React from 'react';
import type {
  ProjectSpaceFact,
  SpaceOverviewResult,
} from '@/services/superwork/projectSpaceApi';
import styles from './style.less';

interface SpaceOverviewTabProps {
  overview: SpaceOverviewResult | null;
  loading: boolean;
  onSelectFact: (fact: ProjectSpaceFact) => void;
  onJumpFacts: () => void;
}

const SOURCE_LABELS: Record<string, string> = {
  EMAIL: '邮件同步',
  KEY_MATTER: '大事儿',
  WORKITEM: '工作项',
  MEETING: '会议',
  FILE_UPLOAD: '项目文件',
  NOTE: '补充笔记',
  CHAT_EXPORT: '聊天记录',
  ARTIFACT: '制品回写',
};

const SpaceOverviewTab: React.FC<SpaceOverviewTabProps> = ({
  overview,
  loading,
  onSelectFact,
  onJumpFacts,
}) => {
  if (loading && !overview) {
    return <div className={styles.emptyHint}>正在加载空间总览...</div>;
  }
  if (!overview) {
    return <div className={styles.emptyHint}>暂未获取到空间总览数据</div>;
  }

  const { summary, pendingArtifacts, recentRuns, latestFacts } = overview;
  const sourceEntries = Object.entries(summary?.bySource || {}).sort(
    (a, b) => b[1] - a[1],
  );

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {summary?.truncated && (
        <Alert
          type="warning"
          showIcon
          message="统计未覆盖全部事实"
          description="当前项目事实量较大，下方汇总数字为前 10,000 条可见事实的下限统计。"
        />
      )}

      <div className={styles.card}>
        <h3 className={styles.sectionTitle}>项目事实健康度</h3>
        <div className={styles.kpiGrid}>
          <div className={styles.kpiTile}>
            <div className={styles.kpiLabel}>可见事实总数</div>
            <div className={styles.kpiValue}>{summary?.total ?? 0}</div>
          </div>
          <div className={styles.kpiTile}>
            <div className={styles.kpiLabel}>近 24 小时新增</div>
            <div className={styles.kpiValue}>{summary?.last24h ?? 0}</div>
          </div>
          <div className={styles.kpiTile}>
            <div className={styles.kpiLabel}>待评审制品</div>
            <div className={styles.kpiValue}>
              {overview.project.artifactInReviewCount}
            </div>
          </div>
          <div className={styles.kpiTile}>
            <div className={styles.kpiLabel}>进行中运行</div>
            <div className={styles.kpiValue}>
              {overview.project.activeRunCount}
            </div>
          </div>
        </div>

        {sourceEntries.length > 0 && (
          <div className={styles.rowMeta} style={{ marginTop: 14 }}>
            {sourceEntries.map(([source, count]) => (
              <span key={source}>
                {SOURCE_LABELS[source] || source}：{count}
              </span>
            ))}
            {summary?.thisWeekZero && <span>· 本周暂无新增事实</span>}
          </div>
        )}
      </div>

      <div className={styles.card}>
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            marginBottom: 10,
          }}
        >
          <h3 className={styles.sectionTitle} style={{ margin: 0 }}>
            待评审制品与近期交付
          </h3>
          <div style={{ display: 'flex', gap: 8 }}>
            <Button
              size="small"
              onClick={() => history.push('/workbench')}
            >
              前往工作台评审
            </Button>
            <Button
              size="small"
              onClick={() => history.push('/ai-runs')}
            >
              查看 AI 运行
            </Button>
          </div>
        </div>

        {pendingArtifacts.length === 0 && recentRuns.length === 0 ? (
          <div className={styles.emptyHint}>当前项目暂无待评审制品或近期运行</div>
        ) : (
          <div>
            {pendingArtifacts.slice(0, 5).map((artifact) => (
              <div
                key={`art-${artifact.id}`}
                className={styles.listRow}
                onClick={() => history.push('/workbench')}
              >
                <div style={{ minWidth: 0 }}>
                  <div className={styles.rowTitle}>
                    <span
                      className={`${styles.dot} ${styles.dotPending}`}
                      style={{ marginRight: 8 }}
                    />
                    {artifact.title || `制品 #${artifact.id}`}
                  </div>
                  <div className={styles.rowMeta}>
                    <span>{artifact.kind || 'ARTIFACT'}</span>
                    <span>待评审</span>
                    {artifact.createdAt && (
                      <span>{artifact.createdAt.slice(0, 16)}</span>
                    )}
                  </div>
                </div>
              </div>
            ))}
            {recentRuns.slice(0, 3).map((run) => (
              <div
                key={`run-${run.id}`}
                className={styles.listRow}
                onClick={() => history.push('/ai-runs')}
              >
                <div style={{ minWidth: 0 }}>
                  <div className={styles.rowTitle}>
                    <span
                      className={`${styles.dot} ${styles.dotOk}`}
                      style={{ marginRight: 8 }}
                    />
                    {run.runNo || `运行 #${run.id}`}
                    {run.summary ? ` · ${run.summary}` : ''}
                  </div>
                  <div className={styles.rowMeta}>
                    <span>{run.kind || 'RUN'}</span>
                    <span>{run.status || '-'}</span>
                    {run.bizDate && <span>{run.bizDate}</span>}
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      <div className={styles.card}>
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            marginBottom: 10,
          }}
        >
          <h3 className={styles.sectionTitle} style={{ margin: 0 }}>
            最新 5 条项目事实
          </h3>
          <Button type="link" size="small" onClick={onJumpFacts}>
            查看全部事实
          </Button>
        </div>

        {latestFacts.length === 0 ? (
          <div className={styles.emptyHint}>暂无已沉淀的项目事实</div>
        ) : (
          latestFacts.map((fact) => (
            <div
              key={fact.id}
              className={styles.listRow}
              onClick={() => onSelectFact(fact)}
            >
              <div style={{ minWidth: 0 }}>
                <div className={styles.rowTitle}>
                  {fact.title || `事实 #${fact.id}`}
                </div>
                {(fact.digest || fact.body) && (
                  <div className={styles.rowDigest}>
                    {fact.digest || fact.body}
                  </div>
                )}
                <div className={styles.rowMeta}>
                  <span>{SOURCE_LABELS[fact.sourceType] || fact.sourceType}</span>
                  <span>{(fact.happenedAt || fact.createdAt || '').slice(0, 16)}</span>
                </div>
              </div>
            </div>
          ))
        )}
      </div>
    </div>
  );
};

export default SpaceOverviewTab;
