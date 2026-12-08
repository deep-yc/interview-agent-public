package com.interview.agent.model;

/**
 * 面试终止原因。
 *
 * <p>为什么要区分：旧实现把「用户主动点退出」「作答超时」「连接断开」全部记成
 * {@code UserQuitException}，编排器与评估器都写成「候选人主动终止」。
 * 结果是报告里给候选人的定性是错的（明明是自己挂着没答，报告说"你主动结束了面试"），
 * 而且排障时无法从日志区分「用户跑了」和「连接被别人掐了」。
 */
public enum TerminationKind {

    /** 正常走完全部题目（未终止）。 */
    NONE,

    /** 用户主动点「结束面试 / 退出」。 */
    USER_QUIT,

    /** 等待作答超时。 */
    TIMEOUT,

    /** WebSocket 连接断开（关页面、网络中断、服务端停机）。 */
    DISCONNECT
}
