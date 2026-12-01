package ru.ozon.uitp.e2e.converter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class VanessaConversionReport {

	public enum Outcome {
		TRANSLATED,
		FALLBACK,
		STUB,
		SKIPPED
	}

	private int totalSteps;
	private int translatedSteps;
	private int fallbackSteps;
	private int stubCount;
	private int skippedCount;
	private int parserDropped;
	private int outlineNotSupported;
	private int contextAfterScenario;
	private int secondContext;
	private int variableTables;
	private int variableDuplicates;
	private int orphanElse;
	private int loops;

	private final Map<String, Integer> stubSources = new LinkedHashMap<>();
	private final Map<String, Integer> skippedSources = new LinkedHashMap<>();

	public void recordStep(Outcome outcome, String source) {
		totalSteps++;
		if (outcome == null) {
			translatedSteps++;
			return;
		}
		switch (outcome) {
			case FALLBACK:
				fallbackSteps++;
				break;
			case STUB:
				stubCount++;
				mergeSource(stubSources, source == null ? "заглушка" : source);
				break;
			case SKIPPED:
				recordSkipped(source == null ? "шаг: остановка сценария" : source);
				break;
			default:
				translatedSteps++;
				break;
		}
	}

	public void recordStub(String source) {
		stubCount++;
		mergeSource(stubSources, source == null ? "заглушка" : source);
	}

	public void recordSkipped(String source) {
		skippedCount++;
		mergeSource(skippedSources, source == null ? "пропущено" : source);
	}

	public void addScenarioDiagnostics(VanessaScenario scenario) {
		if (scenario == null) {
			return;
		}
		parserDropped += scenario.getParserDroppedLines();
		outlineNotSupported += scenario.getOutlineBlocks();
		contextAfterScenario += scenario.getContextAfterScenario();
		secondContext += scenario.getSecondContext();
		variableTables += scenario.getVariableTables();
		variableDuplicates += scenario.getVariableDuplicates();
		for (int i = 0; i < scenario.getContextAfterScenario(); i++) {
			recordSkipped("Section: Контекст после сценария");
		}
		for (int i = 0; i < scenario.getSecondContext(); i++) {
			recordSkipped("Section: повторный Контекст");
		}
		for (int i = 0; i < scenario.getVariableTables(); i++) {
			recordSkipped("Section: Переменные (таблица)");
		}
	}

	public void addOrphanElse() {
		orphanElse++;
	}

	public void addLoop() {
		loops++;
	}

	public void merge(VanessaConversionReport other) {
		if (other == null) {
			return;
		}
		totalSteps += other.totalSteps;
		translatedSteps += other.translatedSteps;
		fallbackSteps += other.fallbackSteps;
		stubCount += other.stubCount;
		skippedCount += other.skippedCount;
		parserDropped += other.parserDropped;
		outlineNotSupported += other.outlineNotSupported;
		contextAfterScenario += other.contextAfterScenario;
		secondContext += other.secondContext;
		variableTables += other.variableTables;
		variableDuplicates += other.variableDuplicates;
		orphanElse += other.orphanElse;
		loops += other.loops;
		for (Map.Entry<String, Integer> e : other.stubSources.entrySet()) {
			stubSources.merge(e.getKey(), e.getValue(), Integer::sum);
		}
		for (Map.Entry<String, Integer> e : other.skippedSources.entrySet()) {
			skippedSources.merge(e.getKey(), e.getValue(), Integer::sum);
		}
	}

	private static void mergeSource(Map<String, Integer> target, String source) {
		target.merge(source, 1, Integer::sum);
	}

	public int getStubCount() {
		return stubCount;
	}

	public int getSkippedCount() {
		return skippedCount;
	}

	public int getTranslatedSteps() {
		return translatedSteps;
	}

	public int getFallbackSteps() {
		return fallbackSteps;
	}

	public int getTotalSteps() {
		return totalSteps;
	}

	public int getParserDropped() {
		return parserDropped;
	}

	public int getOutlineNotSupported() {
		return outlineNotSupported;
	}

	public int getOrphanElse() {
		return orphanElse;
	}

	public boolean hasStrictViolations() {
		return stubCount > 0 || skippedCount > 0 || orphanElse > 0;
	}

	public List<String> headerLines() {
		List<String> lines = new ArrayList<>();
		lines.add("//  Отчёт конвертации: шагов " + totalSteps + " (переведено " + translatedSteps
				+ ", бизнес-шаг " + fallbackSteps + "), заглушек " + stubCount + ", пропущено " + skippedCount);
		if (!stubSources.isEmpty()) {
			lines.add("//  Заглушки: " + renderSources(stubSources));
		}
		if (!skippedSources.isEmpty()) {
			lines.add("//  Пропущено: " + renderSources(skippedSources));
		}
		return lines;
	}

	public List<String> stdoutLines() {
		List<String> lines = new ArrayList<>();
		lines.add("stub_count=" + stubCount + " skipped_count=" + skippedCount
				+ " fallback_count=" + fallbackSteps + " translated_steps=" + translatedSteps
				+ " total_steps=" + totalSteps);
		lines.add("Пропущено по источникам: " + renderSources(skippedSources));
		lines.add("Заглушки по источникам: " + renderSources(stubSources));
		lines.add("Outline: не поддержано: " + outlineNotSupported);
		lines.add("Section: Контекст после сценария — не поддержано: " + contextAfterScenario);
		lines.add("Section: повторный Контекст — не поддержано: " + secondContext);
		lines.add("Section: Переменные (таблица) — не поддержано: " + variableTables);
		lines.add("Section: Переменные: дубликат — последнее значение: " + variableDuplicates);
		lines.add("Ошибка: сиротский «Иначе»: " + orphanElse);
		lines.add("Отброшено парсером: " + parserDropped);
		lines.add("Циклы: " + loops + " (ограничение 100 итераций)");
		return lines;
	}

	public String renderSources(Map<String, Integer> sources) {
		if (sources == null || sources.isEmpty()) {
			return "0";
		}
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Integer> e : sources.entrySet()) {
			if (sb.length() > 0) {
				sb.append("; ");
			}
			sb.append(e.getKey()).append("=").append(e.getValue());
		}
		return sb.toString();
	}
}
