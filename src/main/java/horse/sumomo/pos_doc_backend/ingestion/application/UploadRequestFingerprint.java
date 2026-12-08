package horse.sumomo.pos_doc_backend.ingestion.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import com.yourcompany.pos.api.model.DuplicateAction;

/**
 * Canonical fingerprint of the payload an {@code Idempotency-Key} was first
 * bound to.
 *
 * <p>The fingerprint covers everything the client can vary in an upload
 * request that changes the durable outcome:
 * <ul>
 * <li>the SHA-256 of the spooled archive bytes and the exact byte count (the
 * archive content participates through its digest, so identical content
 * under different digests, or a recompressed archive, is a different
 * payload);</li>
 * <li>the canonical archive filename and the canonical (normalized) eRef
 * derived from it;</li>
 * <li>the canonical display policy number, when supplied;</li>
 * <li>the duplicate action ({@code REJECT} vs {@code KEEP_BOTH}).</li>
 * </ul>
 *
 * <p>Fields are length-prefixed before hashing, so no concatenation of two
 * field values can collide with another concatenation (the classic
 * {@code "ab"+"c"} vs {@code "a"+"bc"} ambiguity). The uploader subject is
 * deliberately not part of the fingerprint: the key is looked up scoped to the
 * uploader, so scope changes produce a "not found" (a fresh upload), not a
 * mismatch.
 *
 * <p>The fingerprint is a one-way digest of protocol data. It is stored but
 * never logged and never returned to clients.
 */
public final class UploadRequestFingerprint {

	private static final String VERSION = "wro001-v1";

	private UploadRequestFingerprint() {
	}

	/**
	 * @param contentSha256    SHA-256 (hex) of the spooled archive bytes
	 * @param compressedBytes  exact spooled byte count
	 * @param canonicalFilename canonical (parser-sanitized) archive filename
	 * @param normalizedEref   normalized eRef, or {@code null}
	 * @param canonicalPolicy trimmed display policy number, or {@code null}
	 * @param duplicateAction  the effective duplicate action
	 * @return lowercase hex SHA-256 fingerprint
	 */
	public static String of(String contentSha256, long compressedBytes, String canonicalFilename,
			String normalizedEref, String canonicalPolicy, DuplicateAction duplicateAction) {
		String action = (duplicateAction == null ? DuplicateAction.REJECT : duplicateAction).name();
		StringBuilder canonical = new StringBuilder(VERSION);
		append(canonical, "sha256", contentSha256);
		append(canonical, "bytes", Long.toString(compressedBytes));
		append(canonical, "filename", canonicalFilename);
		append(canonical, "eref", normalizedEref);
		append(canonical, "policy", canonicalPolicy);
		append(canonical, "action", action);
		return hex(sha256(canonical.toString()));
	}

	/**
	 * Compares two fingerprints without exposing either value.
	 */
	public static boolean matches(String stored, String candidate) {
		if (stored == null || candidate == null) {
			return false;
		}
		return java.security.MessageDigest.isEqual(stored.getBytes(StandardCharsets.UTF_8),
				candidate.getBytes(StandardCharsets.UTF_8));
	}

	private static void append(StringBuilder target, String name, String value) {
		if (value == null) {
			target.append('|').append(name).append(":*|");
			return;
		}
		// Length prefix in code units makes the encoding unambiguous.
		target.append('|').append(name).append(':').append(value.length()).append(':').append(value);
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
	}

	private static String hex(byte[] digest) {
		StringBuilder sb = new StringBuilder(digest.length * 2);
		for (byte b : digest) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

}
