package horse.sumomo.pos_doc_backend.review;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.yourcompany.pos.api.model.ConsultantFolderCount;
import com.yourcompany.pos.api.model.PosRecordStatistics;

import horse.sumomo.pos_doc_backend.persistence.entity.PosRecordEntity;
import horse.sumomo.pos_doc_backend.persistence.entity.StorageObjectEntity;
import horse.sumomo.pos_doc_backend.persistence.model.PosRecordStatus;
import horse.sumomo.pos_doc_backend.persistence.repository.PosRecordRepository;
import horse.sumomo.pos_doc_backend.persistence.repository.StorageObjectRepository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Focused integration test for {@link PosRecordStatisticsService} against the
 * real Spring context, repositories, JPA, and a unique temporary SQLite
 * database. Synthetic fixtures exercise totals, unassigned counting,
 * normalized-name grouping with a deterministic display name, soft-delete
 * exclusion, and metadata updates. eRef/policy numbers are left null so the
 * nullable unique constraints never collide across fixtures.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PosRecordStatisticsServiceIntegrationTest {

	private static final String TEST_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

	@Autowired
	private PosRecordRepository posRecordRepository;

	@Autowired
	private StorageObjectRepository storageObjectRepository;

	@Autowired
	private PosRecordStatisticsService statisticsService;

	@DynamicPropertySource
	static void sqliteUrl(DynamicPropertyRegistry registry) throws Exception {
		Path dbFile = Files.createTempFile("pos-doc-stats-test", ".db");
		dbFile.toFile().deleteOnExit();
		Path.of(dbFile.toString() + "-wal").toFile().deleteOnExit();
		Path.of(dbFile.toString() + "-shm").toFile().deleteOnExit();
		registry.add("SQLITE_URL", () -> "jdbc:sqlite:" + dbFile);
	}

	@BeforeEach
	void clearRecords() {
		this.posRecordRepository.deleteAll();
	}

	@Test
	void totalsGroupByNormalizedNameAndExcludeDeleted() {
		// Three folders map to one consultant via name normalization/whitespace.
		record("Alice Tan", PosRecordStatus.UPLOADED, false);
		record("Alice Tan", PosRecordStatus.REVIEW_REQUIRED, false);
		record("alice  tan", PosRecordStatus.COMPLETED, false);
		// A second, distinct consultant.
		record("Bob Lim", PosRecordStatus.COMPLETED, false);
		// Two unassigned folders: one null, one blank consultant name.
		record(null, PosRecordStatus.UPLOADED, false);
		record("   ", PosRecordStatus.PROCESSING, false);
		// A soft-deleted folder is excluded from every total.
		record("Zoe Qu", PosRecordStatus.COMPLETED, true);

		PosRecordStatistics stats = this.statisticsService.getStatistics();

		assertEquals(6, stats.getTotalFolders());
		assertEquals(2, stats.getUnassignedFolders());

		List<ConsultantFolderCount> byConsultant = stats.getByConsultant();
		assertEquals(2, byConsultant.size());

		// Ordered by normalized key ("alice tan" < "bob lim"); display name is the
		// lexicographically smallest raw spelling ("Alice Tan" over "alice  tan").
		assertEquals("Alice Tan", byConsultant.get(0).getConsultantName());
		assertEquals(3, byConsultant.get(0).getFolderCount());
		assertEquals("Bob Lim", byConsultant.get(1).getConsultantName());
		assertEquals(1, byConsultant.get(1).getFolderCount());
	}

	@Test
	void blankConsultantNameCountsAsUnassigned() {
		record("   ", PosRecordStatus.UPLOADED, false);

		PosRecordStatistics stats = this.statisticsService.getStatistics();

		assertEquals(1, stats.getTotalFolders());
		assertEquals(1, stats.getUnassignedFolders());
		assertTrue(stats.getByConsultant().isEmpty());
	}

	@Test
	void metadataUpdateMovesFolderFromUnassignedToConsultant() {
		PosRecordEntity created = record(null, PosRecordStatus.UPLOADED, false);

		PosRecordStatistics before = this.statisticsService.getStatistics();
		assertEquals(1, before.getUnassignedFolders());
		assertEquals(0, before.getByConsultant().size());

		created.setConsultantName("Carol Chen");
		this.posRecordRepository.saveAndFlush(created);

		PosRecordStatistics after = this.statisticsService.getStatistics();
		assertEquals(1, after.getTotalFolders());
		assertEquals(0, after.getUnassignedFolders());
		assertEquals(1, after.getByConsultant().size());
		assertEquals("Carol Chen", after.getByConsultant().get(0).getConsultantName());
		assertEquals(1, after.getByConsultant().get(0).getFolderCount());
	}

	private PosRecordEntity record(String consultantName, PosRecordStatus status, boolean deleted) {
		StorageObjectEntity archive = this.storageObjectRepository.saveAndFlush(newArchive());
		Instant now = Instant.ofEpochMilli(1_700_000_000_000L);
		PosRecordEntity entity = new PosRecordEntity(UUID.randomUUID(), archive, status, "stats-subject",
				now, now);
		entity.setConsultantName(consultantName);
		if (deleted) {
			entity.markDeleted(now);
		}
		return this.posRecordRepository.saveAndFlush(entity);
	}

	private StorageObjectEntity newArchive() {
		return new StorageObjectEntity(UUID.randomUUID(), "pos-stats/" + UUID.randomUUID(), "archive.zip",
				"application/zip", 128L, TEST_SHA, Instant.ofEpochMilli(1_700_000_000_000L));
	}

}
