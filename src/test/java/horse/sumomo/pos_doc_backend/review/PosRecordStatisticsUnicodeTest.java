package horse.sumomo.pos_doc_backend.review;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import horse.sumomo.pos_doc_backend.persistence.normalization.MetadataNormalizer;
import horse.sumomo.pos_doc_backend.persistence.repository.PosRecordRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PosRecordStatisticsUnicodeTest {

	@Test
	void unicodeWhitespaceNamesRemainUnassignedAndTotalsReconcile() {
		PosRecordRepository records = mock(PosRecordRepository.class);
		when(records.findActiveConsultantNames()).thenReturn(Arrays.asList(
				null, "", " ", "\u00a0", "\u2007", "\u202f", " Consultant A ", "consultant a"));

		var statistics = new PosRecordStatisticsService(records).getStatistics();

		assertEquals(8, statistics.getTotalFolders());
		assertEquals(6, statistics.getUnassignedFolders());
		assertEquals(1, statistics.getByConsultant().size());
		assertEquals(2, statistics.getByConsultant().getFirst().getFolderCount());
		assertEquals("consultant a", MetadataNormalizer.normalizeName(
				statistics.getByConsultant().getFirst().getConsultantName()));
	}
}
