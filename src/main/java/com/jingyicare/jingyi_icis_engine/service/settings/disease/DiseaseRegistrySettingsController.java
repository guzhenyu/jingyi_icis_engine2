package com.jingyicare.jingyi_icis_engine.service.settings.disease;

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

@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class DiseaseRegistrySettingsController {
    @PostMapping("/savediseaseregistry")
    public ResponseEntity<DiseaseRegistrySettingsService.SaveResult> save(
        @RequestBody DiseaseRegistrySettingsService.SaveRequest request
    ) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.save(request));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<DiseaseRegistrySettingsService.SaveResult> malformed() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(
            DiseaseRegistrySettingsService.SaveResult.failure(
                StatusCode.PARSE_JSON_FAILED, "请检查专病库配置格式"));
    }

    private final DiseaseRegistrySettingsService service;
}
