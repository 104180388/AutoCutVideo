package com.autocut.job;

import com.autocut.dto.Models.CutJobResponse;
import com.autocut.dto.Models.CutJobStatus;
import com.autocut.dto.Models.CutRequestDTO;
import com.autocut.service.BatchVideoCutService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Handler thực thi job loại {@link JobType#CUT} thông qua {@link BatchVideoCutService} (cắt song song 2–4 clip).
 */
@Component
public class CutJobHandler implements JobHandler {

    private final BatchVideoCutService batchVideoCutService;
    private final ObjectMapper objectMapper;

    @Autowired
    public CutJobHandler(BatchVideoCutService batchVideoCutService) {
        this(batchVideoCutService, new ObjectMapper());
    }

    public CutJobHandler(BatchVideoCutService batchVideoCutService, ObjectMapper objectMapper) {
        this.batchVideoCutService = batchVideoCutService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    @Override
    public JobType type() {
        return JobType.CUT;
    }

    @Override
    public String handle(JobContext ctx) throws Exception {
        CutRequestDTO request = objectMapper.readValue(ctx.getPayload(), CutRequestDTO.class);
        CutJobResponse response = batchVideoCutService.executeForJobContext(request, ctx);
        if (response.status() == CutJobStatus.FAILED) {
            throw new IllegalStateException(response.error() != null ? response.error() : "Cắt video thất bại");
        }
        return objectMapper.writeValueAsString(response);
    }
}
