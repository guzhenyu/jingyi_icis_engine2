package com.jingyicare.jingyi_icis_engine.service.diseaseregistry;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

import com.jingyicare.jingyi_icis_engine.proto.IcisWebApi.StatusCode;
import com.jingyicare.jingyi_icis_engine.service.diseaseregistry.RegistryResponse.Options;

/** 实验入口不经过通用写入流程，不允许 HTTP 缓存患者结果。 */
@RestController
@RequestMapping("/api/diseaseregistry")
@RequiredArgsConstructor
public class RegistryController {
    record Department(String deptId) {}

    @PostMapping("/options")
    public ResponseEntity<Options> options(@RequestBody Department department) {
        return response(service.options(department.deptId()));
    }

    @PostMapping("/query")
    public ResponseEntity<RegistryResponse> query(@RequestBody RegistryQuery.Request request) {
        return response(service.query(request));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<RegistryResponse> malformed() {
        return response(RegistryResponse.failure(StatusCode.PARSE_JSON_FAILED, "请检查查询参数"));
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private final RegistryService service;
}
