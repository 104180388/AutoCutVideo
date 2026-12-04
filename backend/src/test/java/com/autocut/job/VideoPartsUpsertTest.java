package com.autocut.job;

import com.autocut.dto.Models.Segment;
import com.autocut.entity.SectionEntity;
import com.autocut.entity.TopicEntity;
import com.autocut.entity.VideoPartEntity;
import com.autocut.repository.TopicRepository;
import com.autocut.repository.VideoPartRepository;
import com.autocut.service.BatchVideoCutService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * AC-10 của F09: job CUT xong phải có dòng {@code video_parts} COMPLETED với
 * {@code file_size > 0}.
 *
 * <p>Bản trước chỉ ghi log nên test nào cũng xanh mà DB rỗng. Các test dưới đây
 * khoá việc ghi thật: tra topic đúng theo section_no/topic_no, upsert theo
 * (topic_id, part_no) chứ không tạo dòng trùng, và ghi file_size thật.
 */
class VideoPartsUpsertTest {

    private static Segment seg(int sectionNo, int topicNo, double start, double end) {
        return new Segment("id-1", sectionNo, "Phần 1", topicNo, "Chủ đề A", "chu_de_a",
                "s1", "e1", start, end, List.of());
    }

    private static TopicEntity topic(long id, int sectionNo, int topicNo) {
        SectionEntity section = new SectionEntity();
        section.setSectionNo(sectionNo);
        TopicEntity t = new TopicEntity();
        t.setId(id);
        t.setTopicNo(topicNo);
        t.setSection(section);
        return t;
    }

    @Test
    void ghiVideoPart_completedVoiFileSizeThat() {
        TopicRepository topicRepo = Mockito.mock(TopicRepository.class);
        VideoPartRepository partRepo = Mockito.mock(VideoPartRepository.class);
        Mockito.when(topicRepo.findBySectionVideoIdOrderByPositionAsc(42L))
                .thenReturn(List.of(topic(7L, 1, 2)));
        Mockito.when(partRepo.findByTopicIdOrderByPartNoAsc(7L)).thenReturn(List.of());

        BatchVideoCutService svc = new BatchVideoCutService(null, null, null, null,
                topicRepo, partRepo);

        Path out = Path.of("output/users/u42/cuts/01_chu_de_a.mp4");
        svc.upsertVideoPart(42L, 1, seg(1, 2, 10.0, 40.0), out, 1_234_567L);

        ArgumentCaptor<VideoPartEntity> cap = ArgumentCaptor.forClass(VideoPartEntity.class);
        Mockito.verify(partRepo).save(cap.capture());
        VideoPartEntity saved = cap.getValue();

        Assertions.assertEquals("COMPLETED", saved.getStatus(), "AC-10 đòi status COMPLETED");
        Assertions.assertEquals(1_234_567L, saved.getFileSize(), "AC-10 đòi file_size > 0");
        Assertions.assertEquals(10.0, saved.getStartTime());
        Assertions.assertEquals(40.0, saved.getEndTime());
        Assertions.assertEquals(1, saved.getPartNo());
        Assertions.assertEquals(7L, saved.getTopic().getId(), "phải gắn đúng topic_id");
        Assertions.assertNotNull(saved.getRenderedAt());
        Assertions.assertNotNull(saved.getR2Key(), "r2_key là NOT NULL");
        Assertions.assertNotNull(saved.getCloudUrl(), "cloud_url là NOT NULL");
    }

    @Test
    void ghiVideoPart_khopTheoSectionNoVaTopicNo_khongPhaiViTri() {
        TopicRepository topicRepo = Mockito.mock(TopicRepository.class);
        VideoPartRepository partRepo = Mockito.mock(VideoPartRepository.class);
        // Video có 2 topic, ta cắt topic_no=2 → phải chọn topic id=8, không phải id=7
        Mockito.when(topicRepo.findBySectionVideoIdOrderByPositionAsc(42L))
                .thenReturn(List.of(topic(7L, 1, 1), topic(8L, 1, 2)));
        Mockito.when(partRepo.findByTopicIdOrderByPartNoAsc(8L)).thenReturn(List.of());

        BatchVideoCutService svc = new BatchVideoCutService(null, null, null, null,
                topicRepo, partRepo);

        svc.upsertVideoPart(42L, 1, seg(1, 2, 0.0, 30.0),
                Path.of("output/x.mp4"), 999L);

        ArgumentCaptor<VideoPartEntity> cap = ArgumentCaptor.forClass(VideoPartEntity.class);
        Mockito.verify(partRepo).save(cap.capture());
        Assertions.assertEquals(8L, cap.getValue().getTopic().getId(),
                "Phải khớp topic_no, không lấy topic đầu tiên");
    }

    @Test
    void ghiVideoPart_daCoThiCapNhatKhongTaoDongTrung() {
        TopicRepository topicRepo = Mockito.mock(TopicRepository.class);
        VideoPartRepository partRepo = Mockito.mock(VideoPartRepository.class);
        Mockito.when(topicRepo.findBySectionVideoIdOrderByPositionAsc(42L))
                .thenReturn(List.of(topic(7L, 1, 1)));

        VideoPartEntity existing = new VideoPartEntity();
        existing.setId(99L);
        existing.setPartNo(1);
        existing.setStatus("RENDERING");
        Mockito.when(partRepo.findByTopicIdOrderByPartNoAsc(7L)).thenReturn(List.of(existing));

        BatchVideoCutService svc = new BatchVideoCutService(null, null, null, null,
                topicRepo, partRepo);

        svc.upsertVideoPart(42L, 1, seg(1, 1, 0.0, 30.0),
                Path.of("output/y.mp4"), 555L);

        ArgumentCaptor<VideoPartEntity> cap = ArgumentCaptor.forClass(VideoPartEntity.class);
        Mockito.verify(partRepo, Mockito.times(1)).save(cap.capture());
        Assertions.assertEquals(99L, cap.getValue().getId(),
                "Phải cập nhật dòng cũ (uq_topic_part), không chèn dòng mới");
        Assertions.assertEquals("COMPLETED", cap.getValue().getStatus());
        Assertions.assertEquals(555L, cap.getValue().getFileSize());
    }

    @Test
    void khongCoTopicThiBoQuaKhongNemLoi() {
        TopicRepository topicRepo = Mockito.mock(TopicRepository.class);
        VideoPartRepository partRepo = Mockito.mock(VideoPartRepository.class);
        Mockito.when(topicRepo.findBySectionVideoIdOrderByPositionAsc(42L)).thenReturn(List.of());

        BatchVideoCutService svc = new BatchVideoCutService(null, null, null, null,
                topicRepo, partRepo);

        Assertions.assertDoesNotThrow(() -> svc.upsertVideoPart(42L, 1, seg(1, 1, 0.0, 10.0),
                Path.of("output/z.mp4"), 1L),
                "Job cắt không được hỏng chỉ vì video chưa lưu segments");
        Mockito.verify(partRepo, Mockito.never()).save(Mockito.any());
    }
}
