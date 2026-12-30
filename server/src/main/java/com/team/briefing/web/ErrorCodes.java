package com.team.briefing.web;

public final class ErrorCodes {

    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String UNAUTHORIZED = "UNAUTHORIZED";
    public static final String FORBIDDEN = "FORBIDDEN";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String GENERATION_IN_PROGRESS = "GENERATION_IN_PROGRESS";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    public static final String MSG_INVALID_REQUEST = "请求参数无效";
    public static final String MSG_UNAUTHORIZED = "本地令牌缺失或无效";
    public static final String MSG_FORBIDDEN = "请求来源不被允许";
    public static final String MSG_NOT_FOUND = "资源不存在";
    public static final String MSG_GENERATION_IN_PROGRESS = "已有生成任务排队或运行中";
    public static final String MSG_INTERNAL_ERROR = "服务暂时不可用";

    private ErrorCodes() {
    }
}
