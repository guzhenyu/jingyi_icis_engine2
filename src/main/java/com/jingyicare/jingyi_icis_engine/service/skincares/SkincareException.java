package com.jingyicare.jingyi_icis_engine.service.skincares;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;

/** 业务校验统一抛出，离开锁事务后才转换成接口返回码。 */
public final class SkincareException extends RuntimeException {
    public SkincareException(StatusCode code) {
        super(code.name());
        this.code = code;
    }

    public StatusCode code() {
        return code;
    }

    private final StatusCode code;
}
