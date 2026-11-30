package com.autocut.job;

import com.autocut.dto.Models.*;
import com.autocut.service.BatchVideoCutService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.UUID;

class CutJobHandlerTest {

    @Test
    @DisplayName("CutJobHandler giải mã payload, gọi BatchVideoCutService và trả về JSON kết quả")
    void handle_executesCutJob_andReturnsResultJson() throws Exception {
        BatchVideoCutService mockCutService = Mockito.mock(BatchVideoCutService.class);
        ObjectMapper mapper = new ObjectMapper();
        CutJobHandler handler = new CutJobHandler(mockCutService, mapper);

        CutRequestDTO req = new CutRequestDTO("u1", "l1", "demo.mp4", 30.0, List.of(
                new Segment("s1", 1, "01", 1, "T1", "t1", "S1", "S2", 0.0, 10.0, null)
        ));
        String payloadJson = mapper.writeValueAsString(req);

        JobEntity job = new JobEntity(JobType.CUT, 1L, 10L, payloadJson);
        job.setId(UUID.randomUUID());
        job.setAttempts((short) 1);
        JobRepository mockRepo = Mockito.mock(JobRepository.class);
        JobContext ctx = new JobContext(job, "w1", mockRepo);

        CutJobResponse expectedResp = new CutJobResponse(
                job.getId().toString(), CutJobStatus.COMPLETED, 1, 1, 100, "OK", List.of(), null, null, null
        );
        Mockito.when(mockCutService.executeForJobContext(Mockito.any(CutRequestDTO.class), Mockito.eq(ctx)))
                .thenReturn(expectedResp);

        String resultJson = handler.handle(ctx);

        Assertions.assertEquals(JobType.CUT, handler.type());
        Assertions.assertTrue(resultJson.contains("\"status\":\"COMPLETED\""));
    }
}
