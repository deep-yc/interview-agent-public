import { beforeEach, describe, expect, it } from 'vitest'
import { useChatStore } from './chatStore'

/**
 * 聊天/面试状态机测试。
 *
 * <p>重点覆盖「当前题号」这个新加的状态：它决定前端回传 answer 时带哪一题，
 * 一旦被低分巩固（题号 0）或错误消息污染，答案就会带到错误的题上。
 */
describe('chatStore', () => {
  beforeEach(() => {
    useChatStore.setState({
      messages: [],
      connected: false,
      isInterviewing: false,
      currentStage: '',
      currentQuestionNum: 0,
    })
  })

  it('question 消息会更新当前题号', () => {
    useChatStore.getState().handleServerMessage({ type: 'question', question_num: 3, content: '题目' })
    expect(useChatStore.getState().currentQuestionNum).toBe(3)
  })

  it('题号为 0 的内容（低分巩固）不会覆盖当前题号', () => {
    useChatStore.setState({ currentQuestionNum: 5 })
    useChatStore.getState().handleServerMessage({ type: 'question', question_num: 0, content: '低分巩固内容' })
    expect(useChatStore.getState().currentQuestionNum).toBe(5)
  })

  it('interview_complete 重置题号与面试状态', () => {
    useChatStore.setState({ isInterviewing: true, currentQuestionNum: 7, currentStage: 'interview' })
    useChatStore.getState().handleServerMessage({ type: 'interview_complete' })
    const s = useChatStore.getState()
    expect(s.isInterviewing).toBe(false)
    expect(s.currentQuestionNum).toBe(0)
    expect(s.currentStage).toBe('')
  })

  it('面试中的 error 会结束面试并清空题号', () => {
    useChatStore.setState({ isInterviewing: true, currentQuestionNum: 4, currentStage: 'interview' })
    useChatStore.getState().handleServerMessage({ type: 'error', message: '面试流程异常' })
    const s = useChatStore.getState()
    expect(s.isInterviewing).toBe(false)
    expect(s.currentQuestionNum).toBe(0)
  })

  it('不在面试时的 error 只追加消息，不影响面试状态', () => {
    useChatStore.getState().handleServerMessage({ type: 'error', message: '当前没有进行中的面试' })
    const s = useChatStore.getState()
    expect(s.isInterviewing).toBe(false)
    expect(s.messages).toHaveLength(1)
  })

  it('stage_change 会更新当前阶段', () => {
    useChatStore.getState().handleServerMessage({
      type: 'stage_change', stage: 'evaluation', message: '正在生成评估报告...',
    })
    expect(useChatStore.getState().currentStage).toBe('evaluation')
  })

  it('pong 心跳消息不产生任何 UI 消息', () => {
    useChatStore.getState().handleServerMessage({ type: 'pong' })
    expect(useChatStore.getState().messages).toHaveLength(0)
  })
})
