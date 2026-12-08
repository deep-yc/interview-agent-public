package com.interview.agent.pipeline;

import com.interview.agent.model.TerminationKind;

/**
 * 面试被打断时抛出的受检异常（用户主动退出 / 作答超时 / 连接断开）。
 *
 * <p>编排器捕获后不再推进后续题目，但仍会基于已完成的问答生成评估报告；
 * {@link #getKind()} 让编排器与评估器能区分三种原因，而不是一律写成「用户主动终止」。
 */
public class UserQuitException extends Exception {

    private final TerminationKind kind;

    public UserQuitException() {
        this(TerminationKind.USER_QUIT, "用户主动终止面试");
    }

    public UserQuitException(String message) {
        this(TerminationKind.USER_QUIT, message);
    }

    public UserQuitException(TerminationKind kind, String message) {
        super(message);
        this.kind = kind == null ? TerminationKind.USER_QUIT : kind;
    }

    public TerminationKind getKind() {
        return kind;
    }
}
