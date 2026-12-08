package horse.sumomo.pos_doc_backend.ingestion.application;

/**
 * Validation and canonicalization of the optional {@code Idempotency-Key}
 * upload header.
 *
 * <p>A key is an opaque, client-generated token. It is accepted only as a
 * bounded, printable-ASCII token: 1..200 characters, no leading or trailing
 * whitespace, no inner whitespace, and no control or non-ASCII characters.
 * That keeps the value safe to store, safe to compare byte-for-byte, and safe
 * to never log (it is treated as protocol data, never as display text).
 *
 * <p>Anything else fails closed with
 * {@link IntakeException.Code#INVALID_IDEMPOTENCY_KEY}; the submitted value is
 * never included in the exception or in a log line.
 */
public final class IdempotencyKeys {

	static final int MAX_LENGTH = 200;

	private IdempotencyKeys() {
	}

	/**
	 * @param rawKey the raw header value (may be {@code null} or absent)
	 * @return the key to use, or {@code null} when the client sent none
	 * @throws IntakeException with
	 *             {@link IntakeException.Code#INVALID_IDEMPOTENCY_KEY}
	 */
	public static String normalize(String rawKey) {
		if (rawKey == null) {
			return null;
		}
		// A header that is present but only whitespace is a client bug, not an
		// absent key: reject instead of silently disabling idempotency.
		String trimmed = rawKey.strip();
		if (trimmed.isEmpty() || trimmed.length() > MAX_LENGTH || trimmed.length() != rawKey.length()) {
			throw new IntakeException(IntakeException.Code.INVALID_IDEMPOTENCY_KEY);
		}
		for (int i = 0; i < trimmed.length(); i++) {
			char c = trimmed.charAt(i);
			// Printable ASCII only (0x21..0x7E): excludes space, all control
			// characters (including CR/LF/TAB), and every non-ASCII code point.
			if (c < 0x21 || c > 0x7E) {
				throw new IntakeException(IntakeException.Code.INVALID_IDEMPOTENCY_KEY);
			}
		}
		return trimmed;
	}

}
