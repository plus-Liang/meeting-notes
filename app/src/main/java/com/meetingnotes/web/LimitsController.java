package com.meetingnotes.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * T4.115/C6：公开限额端点（免 token，与 {@code GET /api/v1/version} 同级）。
 * 用途：接入方/前端在提交前就知道 4 小时/400 MB/批量 20/切片口径等上界，不必先打一发 400 才知道边界。
 * 值全部从配置读（@Value 注入），不写死；只含非敏感配置上界，不暴露用户/实例信息。
 * snake_case 键名逐字（D-041），验收按五键逐字比对。
 */
@RestController
@RequestMapping("/api/v1")
public class LimitsController {

    private final long maxDurationSec;
    private final long maxSizeBytes;
    private final int batchMaxFiles;
    private final int sliceSec;
    private final int sliceSnapSec;

    public LimitsController(@Value("${app.task.max-duration-sec}") long maxDurationSec,
                            @Value("${app.task.max-size-bytes}") long maxSizeBytes,
                            @Value("${app.limits.batch-max-files}") int batchMaxFiles,
                            @Value("${app.asr.slice-sec}") int sliceSec,
                            @Value("${app.asr.slice-snap-window-sec}") int sliceSnapSec) {
        this.maxDurationSec = maxDurationSec;
        this.maxSizeBytes = maxSizeBytes;
        this.batchMaxFiles = batchMaxFiles;
        this.sliceSec = sliceSec;
        this.sliceSnapSec = sliceSnapSec;
    }

    @GetMapping("/limits")
    public Map<String, Object> limits() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("max_duration_sec", maxDurationSec);
        body.put("max_size_bytes", maxSizeBytes);
        body.put("batch_max_files", batchMaxFiles);
        body.put("slice_sec", sliceSec);
        body.put("slice_snap_sec", sliceSnapSec);
        return body;
    }
}
