package com.jingyicare.jingyi_icis_engine.service.doctors.overview;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;

/** 仅传递概览中可以明确反馈给用户的业务错误，数据库异常继续上抛并回滚。 */
public final class OverviewRequestException extends RuntimeException {
    public OverviewRequestException(StatusCode code) {
        this(code, null);
    }

    public OverviewRequestException(StatusCode code, String message) {
        super(message);
        this.code = code;
    }

    public StatusCode code() {
        return code;
    }

    private final StatusCode code;
}
