package horse.sumomo.pos_doc_backend.review;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.yourcompany.pos.api.model.ConsultantFolderCount;
import com.yourcompany.pos.api.model.PosRecordStatistics;

import horse.sumomo.pos_doc_backend.persistence.normalization.MetadataNormalizer;
import horse.sumomo.pos_doc_backend.persistence.repository.PosRecordRepository;

/**
 * Read service for {@code GET /api/v1/pos-records/statistics}.
 *
 * <p>Every active (not soft-deleted) POS record represents one folder. Folders
 * are grouped by their consultant, keyed on
 * {@link MetadataNormalizer#normalizeName(String)} so that spelling and
 * whitespace variants of the same consultant collapse into a single group. A
 * record with a {@code null} or blank consultant name is counted as
 * <em>unassigned</em> and is reported separately (it is not part of
 * {@code byConsultant}).
 *
 * <p>Selection is deliberately independent of record status: retained
 * duplicates and OCR-pending records are counted exactly like completed ones;
 * only soft-deleted records are excluded.
 *
 * <p>Determinism:
 * <ul>
 *   <li>The display name for a group is the lexicographically smallest raw
 *       consultant name among that group's records (natural {@link String}
 *       order), so the result never depends on database row order.</li>
 *   <li>{@code byConsultant} is ordered by the normalized group key ascending
 *       (a {@link TreeMap}), which is a total order.</li>
 * </ul>
 */
@Service
public class PosRecordStatisticsService {

	private final PosRecordRepository posRecordRepository;

	public PosRecordStatisticsService(PosRecordRepository posRecordRepository) {
		this.posRecordRepository = Objects.requireNonNull(posRecordRepository);
	}

	@Transactional(readOnly = true)
	public PosRecordStatistics getStatistics() {
		List<String> consultantNames = this.posRecordRepository.findActiveConsultantNames();

		int unassignedFolders = 0;
		TreeMap<String, Group> groups = new TreeMap<>();
		for (String raw : consultantNames) {
			if (raw == null || raw.isBlank()) {
				unassignedFolders++;
				continue;
			}
			String key;
			try {
				key = MetadataNormalizer.normalizeName(raw);
			}
			catch (IllegalArgumentException emptyAfterNormalization) {
				// NFKC turns non-breaking spaces into ordinary whitespace.
				unassignedFolders++;
				continue;
			}
			Group group = groups.computeIfAbsent(key, k -> new Group());
			group.count++;
			if (group.displayName == null || raw.compareTo(group.displayName) < 0) {
				group.displayName = raw;
			}
		}

		List<ConsultantFolderCount> byConsultant = new ArrayList<>(groups.size());
		int assignedFolders = 0;
		for (Group group : groups.values()) {
			byConsultant.add(new ConsultantFolderCount(group.displayName, group.count));
			assignedFolders += group.count;
		}

		return new PosRecordStatistics(unassignedFolders + assignedFolders, unassignedFolders, byConsultant);
	}

	private static final class Group {
		private int count;
		private String displayName;
	}

}
