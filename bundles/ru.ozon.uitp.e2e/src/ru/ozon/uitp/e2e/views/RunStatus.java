package ru.ozon.uitp.e2e.views;

import java.util.Locale;

/**
 * Единый словарь статусов результата прогона моста и его шагов.
 *
 * <p>Контракт {@code bridge-result-<runId>.json}: {@code passed|failed|skipped|aborted|unknown}.
 * Whitelist: PASSED — только {@code passed}; {@code failed}, {@code skipped}, {@code aborted},
 * {@code unknown}, пустая строка и отсутствие ключа — не-PASSED.</p>
 */
public final class RunStatus {

	public static final String PASSED = "passed";
	public static final String FAILED = "failed";
	public static final String SKIPPED = "skipped";
	public static final String ABORTED = "aborted";
	public static final String UNKNOWN = "unknown";

	public static final String UNMATCHED_MARKER = "◎ не сопоставлено";
	public static final String EMULATION_MARKER = "≈ ЭМУЛЯЦИЯ";

	private RunStatus() {
	}

	public static boolean isPassed(String status) {
		return PASSED.equals(status);
	}

	public static boolean isFailed(String status) {
		return FAILED.equals(status);
	}

	public static boolean isSkipped(String status) {
		return SKIPPED.equals(status);
	}

	public static boolean isAborted(String status) {
		return ABORTED.equals(status);
	}

	/** Реально неизвестный статус: {@code unknown}, пусто или отсутствует. */
	public static boolean isUnknown(String status) {
		return status == null || status.isEmpty() || UNKNOWN.equals(status);
	}

	public static boolean isKnown(String status) {
		return isPassed(status) || isFailed(status) || isSkipped(status) || isAborted(status);
	}

	/** Нормализует отсутствующий статус в {@link #UNKNOWN}; пустая строка остаётся пустой. */
	public static String normalize(String status) {
		return status == null ? UNKNOWN : status;
	}

	/** Человекочитаемая подпись статуса для протоколов. */
	public static String label(String status) {
		if (isPassed(status)) {
			return "PASSED";
		}
		if (isFailed(status)) {
			return "FAILED";
		}
		if (isSkipped(status)) {
			return "SKIPPED";
		}
		if (isAborted(status)) {
			return "ABORTED";
		}
		if (isUnknown(status)) {
			return "НЕИЗВЕСТНО";
		}
		return status.toUpperCase(Locale.ROOT);
	}

	/** Бейдж статуса для дерева: неизвестный статус никогда не рендерится как PASSED. */
	public static String badge(String status) {
		if (isPassed(status)) {
			return "[✓ PASSED]";
		}
		if (isFailed(status)) {
			return "[✗ FAILED]";
		}
		if (isSkipped(status)) {
			return "[⏸ SKIPPED]";
		}
		if (isAborted(status)) {
			return "[■ ABORTED]";
		}
		return "[? " + label(status) + "]";
	}
}
