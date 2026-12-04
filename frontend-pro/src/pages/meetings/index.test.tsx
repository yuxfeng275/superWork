import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { ApiRequestError } from '@/services/superwork/api';

const mocks = vi.hoisted(() => ({
  push: vi.fn(),
  getMeetings: vi.fn(),
  getMeeting: vi.fn(),
  getMeetingStatus: vi.fn(),
  uploadMeeting: vi.fn(),
  updateMeetingTranscript: vi.fn(),
  updateMeetingSpeakers: vi.fn(),
  summarizeMeeting: vi.fn(),
  reprocessMeeting: vi.fn(),
  updateMeetingTodo: vi.fn(),
  convertMeetingTodo: vi.fn(),
  confirmMeeting: vi.fn(),
  deleteMeeting: vi.fn(),
  getMeetingAudioBlob: vi.fn(),
  getProjects: vi.fn(),
  getUsers: vi.fn(),
  getProjectTree: vi.fn(),
  getRequirements: vi.fn(),
  getProjectMembers: vi.fn(),
}));

const pieProbe = vi.hoisted(() => ({
  props: undefined as { data?: Array<{ x: string; y: number }> } | undefined,
}));

vi.mock('@umijs/max', () => ({ history: { push: mocks.push } }));

vi.mock('@ant-design/plots', () => ({
  Pie: (props: { data?: Array<{ x: string; y: number }> }) => {
    pieProbe.props = props;
    return <div data-testid="speaker-pie" />;
  },
}));

vi.mock('@/services/superwork/api', async (importOriginal) => ({
  ...await importOriginal<typeof import('@/services/superwork/api')>(),
  superworkApi: {
    getMeetings: mocks.getMeetings,
    getMeeting: mocks.getMeeting,
    getMeetingStatus: mocks.getMeetingStatus,
    uploadMeeting: mocks.uploadMeeting,
    updateMeetingTranscript: mocks.updateMeetingTranscript,
    updateMeetingSpeakers: mocks.updateMeetingSpeakers,
    summarizeMeeting: mocks.summarizeMeeting,
    reprocessMeeting: mocks.reprocessMeeting,
    updateMeetingTodo: mocks.updateMeetingTodo,
    convertMeetingTodo: mocks.convertMeetingTodo,
    confirmMeeting: mocks.confirmMeeting,
    deleteMeeting: mocks.deleteMeeting,
    getMeetingAudioBlob: mocks.getMeetingAudioBlob,
    getProjects: mocks.getProjects,
    getUsers: mocks.getUsers,
    getProjectTree: mocks.getProjectTree,
    getRequirements: mocks.getRequirements,
    getProjectMembers: mocks.getProjectMembers,
  },
}));

import MeetingsPage from './index';

const listRow = {
  id: 5,
  title: 'CDP 项目周会',
  meetingDate: '2026-09-16',
  durationSeconds: 3725,
  status: 'DRAFT' as const,
};

const detail = {
  id: 5,
  title: 'CDP 项目周会',
  meetingDate: '2026-09-16',
  durationSeconds: 3725,
  status: 'DRAFT' as const,
  generationModel: 'glm-5',
  segments: [
    {
      seq: 1,
      startMs: 0,
      endMs: 8320,
      speaker: 'SPEAKER_00',
      text: '开场介绍 CDP 与 MA 目标',
      edited: false,
    },
    {
      seq: 2,
      startMs: 8320,
      endMs: 20320,
      speaker: 'SPEAKER_01',
      text: '埋点方案再确认',
      edited: false,
    },
  ],
  speakers: [{ speakerLabel: 'SPEAKER_00', displayName: '张三' }],
  summary: {
    summary: '本次会议对齐交付节奏。',
    keywords: ['CDP', 'MA'],
    sections: [
      {
        title: '开场与目标对齐',
        content: '确认本期目标。',
        startMs: 0,
        endMs: 8320,
        segmentRefs: [1],
      },
    ],
    speakerPoints: [
      {
        speaker: 'SPEAKER_00',
        points: ['补充埋点文档'],
        segmentRefs: [1],
      },
    ],
    decisions: [
      {
        content: '本期只做 CDP',
        excerpt: '开场介绍 CDP 与 MA 目标',
        startMs: 0,
        segmentRefs: [1],
      },
    ],
    risks: [
      {
        content: 'MA 排期紧张',
        severity: '高',
        excerpt: '埋点方案再确认',
        startMs: 8320,
        segmentRefs: [2],
      },
    ],
  },
  todos: [
    {
      id: 9,
      title: '补充埋点方案',
      dueText: '下周五',
      dueDate: null,
      status: 'DRAFT' as const,
    },
  ],
};

beforeEach(() => {
  vi.clearAllMocks();
  pieProbe.props = undefined;
  window.history.pushState({}, '', '/meetings');
  mocks.getMeetings.mockResolvedValue({
    records: [listRow],
    total: 1,
    size: 10,
    current: 1,
  });
  mocks.getProjects.mockResolvedValue({
    records: [],
    total: 0,
    current: 1,
    size: 200,
  });
  mocks.getUsers.mockResolvedValue({
    records: [],
    total: 0,
    current: 1,
    size: 200,
  });
  mocks.getProjectTree.mockResolvedValue([]);
  mocks.getRequirements.mockResolvedValue({
    records: [],
    total: 0,
    current: 1,
    size: 200,
  });
  mocks.getProjectMembers.mockResolvedValue([]);
  mocks.getMeetingAudioBlob.mockResolvedValue(new Blob(['audio']));
  mocks.uploadMeeting.mockResolvedValue(listRow);
  mocks.convertMeetingTodo.mockResolvedValue({
    ...detail.todos[0],
    status: 'CREATED',
    actionType: 'TASK',
    targetId: 77,
    targetTitle: '补充埋点方案',
  });
});

describe('MeetingsPage 列表', () => {
  it('渲染列表并通过上传 Modal 以 FormData 提交', async () => {
    render(<MeetingsPage />);
    expect(await screen.findByText('CDP 项目周会')).toBeInTheDocument();
    expect(screen.getByText('草稿')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /上传录音/ }));
    const dialog = await screen.findByRole('dialog');
    const file = new File(['audio'], 'weekly.m4a', { type: 'audio/mp4' });
    const fileInput = dialog.querySelector(
      'input[type="file"]',
    ) as HTMLInputElement;
    fireEvent.change(fileInput, { target: { files: [file] } });
    fireEvent.change(screen.getByPlaceholderText('例如：CDP 项目周会'), {
      target: { value: '复盘会' },
    });
    fireEvent.click(within(dialog).getByRole('button', { name: /上\s*传/ }));

    await waitFor(() =>
      expect(mocks.uploadMeeting).toHaveBeenCalledWith({
        file,
        title: '复盘会',
        meetingDate: expect.stringMatching(/^\d{4}-\d{2}-\d{2}$/),
        projectId: undefined,
      }),
    );
  });

  it('轮询状态，终态后停止', async () => {
    vi.useFakeTimers();
    try {
      mocks.getMeetings
        .mockResolvedValueOnce({
          records: [
            {
              id: 5,
              title: 'CDP 项目周会',
              meetingDate: '2026-09-16',
              durationSeconds: null,
              status: 'TRANSCRIBING',
            },
          ],
          total: 1,
          size: 10,
          current: 1,
        })
        .mockResolvedValue({
          records: [listRow],
          total: 1,
          size: 10,
          current: 1,
        });
      mocks.getMeetingStatus.mockResolvedValue({ status: 'DRAFT' });

      render(<MeetingsPage />);
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0);
      });
      expect(mocks.getMeetingStatus).not.toHaveBeenCalled();

      await act(async () => {
        await vi.advanceTimersByTimeAsync(3000);
      });
      expect(mocks.getMeetingStatus).toHaveBeenCalledTimes(1);
      expect(mocks.getMeetings).toHaveBeenCalledTimes(2);

      await act(async () => {
        await vi.advanceTimersByTimeAsync(12000);
      });
      expect(mocks.getMeetingStatus).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('MeetingsPage 详情', () => {
  beforeEach(() => {
    window.history.pushState({}, '', '/meetings/5');
    mocks.getMeeting.mockResolvedValue(detail);
  });

  it('渲染关键词、章节速览与发言统计图', async () => {
    render(<MeetingsPage />);

    expect(await screen.findByText('开场与目标对齐')).toBeInTheDocument();
    expect(screen.getByText('CDP')).toBeInTheDocument();
    expect(screen.getByText('MA')).toBeInTheDocument();
    expect(screen.getByTestId('speaker-pie')).toBeInTheDocument();
    // 说话人时长降序：SPEAKER_01 12s > 张三(SPEAKER_00) 8s
    expect(pieProbe.props?.data).toEqual([
      { x: 'SPEAKER_01', y: 12 },
      { x: '张三', y: 8 },
    ]);
    expect(screen.getByText('补充埋点文档')).toBeInTheDocument();
  });

  it('待办转任务在未选需求时以 requirementId: undefined 提交', async () => {
    render(<MeetingsPage />);
    expect(await screen.findByDisplayValue('补充埋点方案')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /转任务/ }));
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: /创\s*建/ }));

    await waitFor(() =>
      expect(mocks.convertMeetingTodo).toHaveBeenCalledWith(
        5,
        9,
        expect.objectContaining({
          actionType: 'TASK',
          requirementId: undefined,
        }),
      ),
    );
  });

  it('保存时仍可编辑，迟到回执只清未改变且已经确认的分段', async () => {
    let acknowledge!: (segments: typeof detail.segments) => void;
    mocks.updateMeetingTranscript.mockReturnValueOnce(new Promise((resolve) => { acknowledge = resolve; }));
    render(<MeetingsPage />);
    const first = await screen.findByRole('textbox', { name: '第 1 段转写' });
    const second = screen.getByRole('textbox', { name: '第 2 段转写' });
    fireEvent.change(first, { target: { value: '第一段已提交的字' } });
    fireEvent.change(second, { target: { value: '第二段已提交的字' } });
    fireEvent.click(screen.getByRole('button', { name: '保存校正稿' }));
    expect(mocks.updateMeetingTranscript).toHaveBeenCalledExactlyOnceWith(5, [
      { seq: 1, speaker: 'SPEAKER_00', text: '第一段已提交的字' },
      { seq: 2, speaker: 'SPEAKER_01', text: '第二段已提交的字' },
    ]);

    fireEvent.change(first, { target: { value: '第一段已提交的字，后加一个字' } });
    await act(async () => acknowledge([
      { ...detail.segments[0], text: '第一段已提交的字', edited: true },
      { ...detail.segments[1], text: '第二段已提交的字', edited: true },
    ]));
    expect(first).toHaveValue('第一段已提交的字，后加一个字');
    expect(second).toHaveValue('第二段已提交的字');
    expect(within(first.closest('.sw-meeting-segment') as HTMLElement).getByText('未保存')).toBeVisible();
    expect(within(second.closest('.sw-meeting-segment') as HTMLElement).queryByText('未保存')).not.toBeInTheDocument();
  });

  it('文件请求失败可单独重试，录音恢复不改变校正草稿或重新读取会议', async () => {
    mocks.getMeetingAudioBlob.mockRejectedValueOnce(new Error('synthetic audio failure'));
    const makeUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValueOnce('blob:synthetic-meeting-recording');
    try {
      const { container } = render(<MeetingsPage />);
      const first = await screen.findByRole('textbox', { name: '第 1 段转写' });
      fireEvent.change(first, { target: { value: '等待录音时写的校正稿' } });
      expect(await screen.findByText('录音暂时无法播放')).toBeVisible();
      expect(screen.queryByText('音频加载中…')).not.toBeInTheDocument();
      fireEvent.click(screen.getByRole('button', { name: '重新加载录音' }));

      await waitFor(() => expect(container.querySelector('audio'))
        .toHaveAttribute('src', 'blob:synthetic-meeting-recording'));
      expect(first).toHaveValue('等待录音时写的校正稿');
      expect(mocks.getMeetingAudioBlob.mock.calls).toEqual([[5], [5]]);
      expect(mocks.getMeeting).toHaveBeenCalledTimes(1);
    } finally {
      makeUrl.mockRestore();
    }
  });


  it('较早发出的确认纪要回执保留较晚已确认的校正稿', async () => {
    let confirm!: (result: { status: string }) => void;
    mocks.confirmMeeting.mockReturnValueOnce(new Promise((resolve) => { confirm = resolve; }));
    mocks.updateMeetingTranscript.mockResolvedValueOnce([
      { ...detail.segments[0], text: '已保存的新校正稿', edited: true }, detail.segments[1],
    ]);
    render(<MeetingsPage />);
    const first = await screen.findByRole('textbox', { name: '第 1 段转写' });
    fireEvent.click(screen.getByRole('button', { name: /确认纪要/ }));

    fireEvent.change(first, { target: { value: '已保存的新校正稿' } });
    fireEvent.click(screen.getByRole('button', { name: '保存校正稿' }));
    await waitFor(() => expect(screen.getByRole('button', { name: '保存校正稿' })).toBeDisabled());
    await act(async () => confirm({ status: 'CONFIRMED' }));

    expect(await screen.findByText('已确认')).toBeVisible();
    expect(first).toHaveValue('已保存的新校正稿');
    const second = screen.getByRole('textbox', { name: '第 2 段转写' });
    fireEvent.change(second, { target: { value: '第二段的新修改' } });
    mocks.updateMeetingTranscript.mockResolvedValueOnce([]);
    fireEvent.click(screen.getByRole('button', { name: '保存校正稿' }));
    expect(mocks.updateMeetingTranscript.mock.calls[1][1][0].text).toBe('已保存的新校正稿');
  });

  it('迟到的说话人保存只更新名称，已确认的分段仍在', async () => {
    let rename!: (result: Array<{ speakerLabel: string; displayName: string }>) => void;
    mocks.updateMeetingSpeakers.mockReturnValueOnce(new Promise((resolve) => { rename = resolve; }));
    mocks.updateMeetingTranscript.mockResolvedValueOnce([
      { ...detail.segments[0], text: '保留这份校正稿', edited: true }, detail.segments[1],
    ]);
    render(<MeetingsPage />);
    const first = await screen.findByRole('textbox', { name: '第 1 段转写' });
    fireEvent.click(screen.getByRole('button', { name: '说话人命名' }));
    const dialog = await screen.findByRole('dialog', { name: '说话人命名' });
    fireEvent.change(within(dialog).getByPlaceholderText('显示名，如：张三'), { target: { value: '新显示名' } });
    fireEvent.click(within(dialog).getByRole('button', { name: /保\s*存/ }));
    expect(mocks.updateMeetingSpeakers).toHaveBeenCalledTimes(1);
    fireEvent.click(within(dialog).getByRole('button', { name: /取\s*消/ }));
    fireEvent.change(first, { target: { value: '保留这份校正稿' } });
    fireEvent.click(screen.getByRole('button', { name: '保存校正稿' }));
    await waitFor(() => expect(screen.getByRole('button', { name: '保存校正稿' })).toBeDisabled());

    await act(async () => rename([{ speakerLabel: 'SPEAKER_00', displayName: '新显示名' }]));
    const segment = first.closest('.sw-meeting-segment') as HTMLElement;
    expect(await within(segment).findByText('新显示名')).toBeVisible();
    expect(first).toHaveValue('保留这份校正稿');
  });

  it.each([[403, undefined], [200, 404], [401, undefined]])(
    '详情重读被拒后撤下旧正文并释放旧录音（HTTP %s、业务码 %s）',
    async (httpStatus, code) => {
      mocks.getMeeting.mockResolvedValueOnce(detail)
        .mockRejectedValueOnce(new ApiRequestError('synthetic denied', httpStatus, code));
      mocks.summarizeMeeting.mockResolvedValueOnce({ status: 'SUMMARIZING' });
      const makeUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValueOnce('blob:synthetic-revoked-meeting');
      const revoke = vi.spyOn(URL, 'revokeObjectURL');
      try {
        const { container } = render(<MeetingsPage />);
        const input = await screen.findByRole('textbox', { name: '第 1 段转写' });
        expect(input).toHaveValue(detail.segments[0].text);
        await waitFor(() => expect(container.querySelector('audio'))
          .toHaveAttribute('src', 'blob:synthetic-revoked-meeting'));

        fireEvent.click(screen.getByRole('button', { name: /重新总结/ }));
        expect(await screen.findByText('这场会议已不可查看')).toBeVisible();
        expect(screen.queryByRole('textbox', { name: '第 1 段转写' })).not.toBeInTheDocument();
        expect(container.querySelector('audio')).toBeNull();
        await waitFor(() => expect(revoke).toHaveBeenCalledWith('blob:synthetic-revoked-meeting'));
      } finally {
        makeUrl.mockRestore();
        revoke.mockRestore();
      }
    },
  );


  it('处理状态轮询先返回明确拒绝时，同样撤下旧正文和录音', async () => {
    mocks.getMeeting.mockResolvedValueOnce({ ...detail, status: 'SUMMARIZING' });
    mocks.getMeetingStatus.mockRejectedValueOnce(new ApiRequestError('synthetic denied', 200, 404));
    const makeUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValueOnce('blob:synthetic-poll-revoked');
    const revoke = vi.spyOn(URL, 'revokeObjectURL');
    try {
      const { container } = render(<MeetingsPage />);
      const before = await screen.findByRole('textbox', { name: '第 1 段转写' });
      expect(before).toHaveValue(detail.segments[0].text);
      await waitFor(() => expect(container.querySelector('audio'))
        .toHaveAttribute('src', 'blob:synthetic-poll-revoked'));

      expect(await screen.findByText('这场会议已不可查看', {}, { timeout: 6000 })).toBeVisible();
      expect(screen.queryByRole('textbox', { name: '第 1 段转写' })).not.toBeInTheDocument();
      expect(container.querySelector('audio')).toBeNull();
      expect(mocks.getMeetingStatus).toHaveBeenCalledExactlyOnceWith(5);
      expect(mocks.getMeeting).toHaveBeenCalledTimes(1);
      await waitFor(() => expect(revoke).toHaveBeenCalledWith('blob:synthetic-poll-revoked'));
    } finally {
      makeUrl.mockRestore();
      revoke.mockRestore();
    }
  });


  it('轮询撤权后重新获权的待办草稿不受旧保存回执影响', async () => {
    let oldReply!: (result: typeof detail.todos[0]) => void;
    mocks.updateMeetingTodo.mockReturnValueOnce(new Promise((resolve) => { oldReply = resolve; }));
    mocks.getMeeting.mockResolvedValueOnce({ ...detail, status: 'SUMMARIZING' })
      .mockResolvedValueOnce({ ...detail, todos: [{ ...detail.todos[0], title: '重新授权后的待办' }] });
    mocks.getMeetingStatus.mockRejectedValueOnce(new ApiRequestError('synthetic denied', 403));
    render(<MeetingsPage />);
    const old = await screen.findByRole('textbox', { name: '待办标题' });
    fireEvent.change(old, { target: { value: '撤权前提交的内容' } });
    fireEvent.click(screen.getByRole('button', { name: '保存待办' }));
    expect(mocks.updateMeetingTodo).toHaveBeenCalledExactlyOnceWith(5, 9,
      expect.objectContaining({ title: '撤权前提交的内容' }));

    expect(await screen.findByText('这场会议已不可查看', {}, { timeout: 6000 })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /重\s*试/ }));
    const renewed = await screen.findByRole('textbox', { name: '待办标题' });
    expect(renewed).toHaveValue('重新授权后的待办');
    fireEvent.change(renewed, { target: { value: '重新授权后仍在编辑的草稿' } });

    await act(async () => oldReply({ ...detail.todos[0], title: '撤权前的迟到成功' }));
    expect(renewed).toHaveValue('重新授权后仍在编辑的草稿');
    expect(screen.queryByDisplayValue('撤权前的迟到成功')).not.toBeInTheDocument();

    mocks.updateMeetingTodo.mockResolvedValueOnce({ ...detail.todos[0], title: '重新授权后仍在编辑的草稿' });
    fireEvent.click(screen.getByRole('button', { name: '保存待办' }));
    expect(mocks.updateMeetingTodo).toHaveBeenLastCalledWith(5, 9,
      expect.objectContaining({ title: '重新授权后仍在编辑的草稿' }));
  });

  it('同授权内保存后又编辑，旧回执只认已提交版本，不清写在后面的内容', async () => {
    let finish!: (result: typeof detail.todos[0]) => void;
    mocks.updateMeetingTodo.mockReturnValueOnce(new Promise((resolve) => { finish = resolve; }));
    render(<MeetingsPage />);
    const input = await screen.findByRole('textbox', { name: '待办标题' });
    fireEvent.change(input, { target: { value: '提交时的标题' } });
    fireEvent.click(screen.getByRole('button', { name: '保存待办' }));
    fireEvent.change(input, { target: { value: '随后继续编辑的标题' } });

    await act(async () => finish({ ...detail.todos[0], title: '提交时的标题' }));
    expect(input).toHaveValue('随后继续编辑的标题');
    expect(mocks.updateMeetingTodo).toHaveBeenCalledTimes(1);
  });

});
