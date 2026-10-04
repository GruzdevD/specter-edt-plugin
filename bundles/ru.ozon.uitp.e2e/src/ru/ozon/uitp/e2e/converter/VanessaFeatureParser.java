package ru.ozon.uitp.e2e.converter;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Парсер файлов сценариев Vanessa Automation (.feature / Gherkin).
 * Поддерживает ключевые слова на русском и английском языках, теги, параметры и шаги.
 */
public class VanessaFeatureParser {

	private static final Pattern FEATURE_PATTERN = Pattern.compile("^\\s*(?:Функционал|Функция|Свойство|Feature)\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern SCENARIO_PATTERN = Pattern.compile("^\\s*(?:Сценарий|Структура сценария|Scenario|Scenario Outline)\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern TAG_PATTERN = Pattern.compile("@([\\w\\-]+)");
	private static final Pattern STEP_PATTERN = Pattern.compile("^\\s*(Дано|Когда|Тогда|И|Но|Given|When|Then|And|But)\\s+(.*)$", Pattern.CASE_INSENSITIVE);

	// Состояние сборки docstring-блока («"""bsl … """»). Поля, а не локальные переменные:
	// прикрепление накопленного кода к созданному шагу (attachPendingDocstring) вызывается
	// из нескольких веток разбора.
	private boolean docstring = false;
	private String docstringLanguage = "bsl";
	private List<String> docstringLines = new ArrayList<>();
	private boolean docstringPending = false;

	/** [rev2f1] Текущая секция сценария (маркер «* Имя секции»); null до первой секции. */
	private String currentSection = null;

	/**
	 * Парсит .feature файл и возвращает список найденных сценариев.
	 */
	public List<VanessaScenario> parseFeatureFile(File file) throws IOException {
		List<VanessaScenario> scenarios = new ArrayList<>();
		if (!file.exists() || !file.isFile()) {
			return scenarios;
		}

		String featureName = file.getName().replaceFirst("[.][^.]+$", "");
		List<String> currentTags = new ArrayList<>();
		VanessaScenario currentScenario = null;
		docstring = false;
		docstringLanguage = "bsl";
		docstringLines = new ArrayList<>();
		docstringPending = false;
		currentSection = null;

		try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
			String line;
			int lineNum = 0;

			while ((line = reader.readLine()) != null) {
				lineNum++;
				String trimmed = line.trim();

				// Пропуск пустых строк и комментариев
				if (trimmed.isEmpty() || trimmed.startsWith("#")) {
					continue;
				}

				// Поиск тегов (@smoke, @regress, etc.)
				if (trimmed.startsWith("@")) {
					Matcher tagMatcher = TAG_PATTERN.matcher(trimmed);
					while (tagMatcher.find()) {
						currentTags.add(tagMatcher.group(1));
					}
					continue;
				}

				// Поиск заголовка функционала (Feature:)
				Matcher featureMatcher = FEATURE_PATTERN.matcher(line);
				if (featureMatcher.find()) {
					featureName = featureMatcher.group(1).trim();
					continue;
				}

				// [rev2f1] Маркер секции сценария Vanessa («* Имя секции»): запоминаем
				// для последующих шагов (конвертер опускает канало-B секции при
				// раскрытии макросов; маркер сам шагом НЕ является).
				if (trimmed.startsWith("*") && trimmed.length() > 1) {
					currentSection = trimmed.substring(1).trim();
					continue;
				}

				// Поиск начала сценария (Сценарий:)
				Matcher scenarioMatcher = SCENARIO_PATTERN.matcher(line);
				if (scenarioMatcher.find()) {
					String scenarioName = scenarioMatcher.group(1).trim();
					currentScenario = new VanessaScenario(featureName, scenarioName, file);
					for (String tag : currentTags) {
						currentScenario.addTag(tag);
					}
					currentTags.clear();
					scenarios.add(currentScenario);
					continue;
				}

				// Поиск шагов (Дано, Когда, Тогда, И, Но)
				if (currentScenario != null) {
					// Docstring-блок шага: «"""bsl … """» (тег языка после открывающих
					// кавычек). В Gherkin docstring идёт СРАЗУ ПОСЛЕ строки шага, поэтому
					// при закрытии код прикрепляется к ПОСЛЕДНЕМУ созданному шагу. Строки
					// кода больше не протекают в поток шагов/таблиц/блочных маркеров —
					// раньше «Если НЕ ЗначениеЗаполнено(Заявка) Тогда» из кода превращалась
					// в IF-блок и валила сценарий в SKIPPED.
					if (trimmed.startsWith("\"\"\"")) {
						if (docstring) {
							// Закрывающие кавычки — конец docstring: прикрепляем код
							// к последнему шагу сценария (владельцу docstring).
							docstring = false;
							docstringPending = true;
							attachPendingDocstring(lastStep(currentScenario));
						} else {
							// Открывающие кавычки (возможно, с тегом языка: """bsl).
							docstring = true;
							docstringLanguage = trimmed.substring(3).trim();
							if (docstringLanguage.isEmpty()) {
								docstringLanguage = "bsl";
							}
							docstringLines.clear();
						}
						continue;
					}
					if (docstring) {
						docstringLines.add(line);
						continue;
					}

					Matcher stepMatcher = STEP_PATTERN.matcher(line);
					if (stepMatcher.find()) {
						String keyword = stepMatcher.group(1).toLowerCase();
						String stepText = stepMatcher.group(2).trim();

						VanessaStep.StepType type = mapStepType(keyword);
						VanessaStep step = new VanessaStep(type, stepText, lineNum);
						step.setIndent(indentOf(line));
						step.setSection(currentSection);
						extractParameters(stepText, step);

						currentScenario.addStep(step);
					} else if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
						// Табличные данные шага
						if (!currentScenario.getSteps().isEmpty()) {
							VanessaStep lastStep = currentScenario.getSteps().get(currentScenario.getSteps().size() - 1);
							lastStep.addTableRow(trimmed);
						}
					} else {
						// Блочные маркеры условной логики (Если/ИначеЕсли/Иначе/КонецЕсли/Пока).
						// Сохраняем как структурную разметку, чтобы конвертер мог раскрыть
						// макрос: разрешить условие константой по значению параметра вызова.
						VanessaStep.BlockType block = detectBlock(trimmed);
						if (block != VanessaStep.BlockType.NONE) {
							VanessaStep blockStep = makeBlockStep(block, trimmed, lineNum);
							blockStep.setIndent(indentOf(line));
							blockStep.setSection(currentSection);
							currentScenario.addStep(blockStep);
						}
					}
				}
			}
		}

		return scenarios;
	}

	/**
	 * Отступ строки .feature: ведущие пробелы, табуляция считается за 4 пробела.
	 * Нужен конвертеру для Vanessa-семантики закрытия условных блоков по dedent.
	 */
	private static int indentOf(String line) {
		int n = 0;
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == ' ') {
				n++;
			} else if (c == '\t') {
				n += 4;
			} else {
				break;
			}
		}
		return n;
	}

	private VanessaStep.StepType mapStepType(String keyword) {
		switch (keyword) {
			case "дано":
			case "given":
				return VanessaStep.StepType.GIVEN;
			case "когда":
			case "when":
				return VanessaStep.StepType.WHEN;
			case "тогда":
			case "then":
				return VanessaStep.StepType.THEN;
			case "но":
			case "but":
				return VanessaStep.StepType.BUT;
			case "и":
			case "and":
			default:
				return VanessaStep.StepType.AND;
		}
	}

	/**
	 * Распознаёт блочный маркер в строке (Если ... Тогда / ИначеЕсли ... Тогда / Иначе /
	 * КонецЕсли / Пока ... Тогда). Возвращает NONE, если строка не является структурным маркером.
	 */
	private VanessaStep.BlockType detectBlock(String trimmed) {
		String t = trimmed.toLowerCase();
		if (t.startsWith("если ") || t.startsWith("если'") || t.startsWith("\"если")) {
			return VanessaStep.BlockType.IF;
		}
		// C1: «ИначеЕсли» проверяется ДО «Иначе» («иначеесли».startsWith("иначе") = true,
		// иначе цепочка ИначеЕсли превращалась в безусловный ELSE). Поддержаны также
		// англ. «elseif»/«else if». Условие ветки сохраняется в тексте шага.
		if (t.startsWith("иначеесли") || t.startsWith("иначесли") || t.startsWith("иначе если")
				|| t.startsWith("elseif") || t.startsWith("else if")) {
			return VanessaStep.BlockType.ELSE_IF;
		}
		if (t.startsWith("иначе")) {
			return VanessaStep.BlockType.ELSE;
		}
		if (t.startsWith("конец если") || trimmed.equalsIgnoreCase("КонецЕсли")) {
			return VanessaStep.BlockType.END_IF;
		}
		if (t.startsWith("пока ") && t.contains("тогда")) {
			return VanessaStep.BlockType.WHILE;
		}
		return VanessaStep.BlockType.NONE;
	}

	/**
	 * Прикрепляет накопленный docstring-блок к шагу-владельцу (последнему созданному
	 * шагу сценария — в Gherkin docstring идёт сразу после строки шага). Если шага
	 * ещё нет (docstring до первого шага) — код отбрасывается. Строки docstring не
	 * проходят через поток шагов/таблиц/блочных маркеров.
	 */
	private void attachPendingDocstring(VanessaStep step) {
		if (step != null && docstringPending) {
			// Каждая строка docstring завершается переносом (в Gherkin docstring —
			// построчный литерал), поэтому последняя строка тоже заканчивается '\n'.
			StringBuilder code = new StringBuilder();
			for (String docstringLine : docstringLines) {
				code.append(docstringLine).append('\n');
			}
			step.setCodeBlock(code.toString());
		}
		docstringPending = false;
		docstringLines.clear();
	}

	/** Последний созданный шаг сценария (владелец docstring) либо null. */
	private static VanessaStep lastStep(VanessaScenario scenario) {
		if (scenario == null || scenario.getSteps().isEmpty()) {
			return null;
		}
		return scenario.getSteps().get(scenario.getSteps().size() - 1);
	}

	/**
	 * Создаёт шаг-маркер блока с типом AND (для совместимости) и блоковой разметкой.
	 */
	private VanessaStep makeBlockStep(VanessaStep.BlockType block, String text, int lineNum) {
		VanessaStep step = new VanessaStep(VanessaStep.StepType.AND, text, lineNum);
		step.setBlockType(block);
		return step;
	}

	/**
	 * [rev2batch17] Извлечение параметров в кавычках с учётом экранирования
	 * (общая утилита: используется парсером шагов и сопоставлением макросов
	 * VanessaToBslConverter.matchMacroName — усечённые значения вызова макроса
	 * сеяли в BSL обрезанные литералы).
	 *
	 * @param text исходный текст шага/вызова
	 * @return список значений в кавычках (развернутые экранированные кавычки)
	 */
	public static List<String> extractQuotedValues(String text) {
		List<String> out = new ArrayList<>();
		if (text == null) {
			return out;
		}
		int n = text.length();
		int i = 0;
		while (i < n) {
			char c = text.charAt(i);
			if (c != '"' && c != '\'') {
				i++;
				continue;
			}
			char quote = c;
			StringBuilder value = new StringBuilder();
			int j = i + 1;
			boolean closed = false;
			while (j < n) {
				char v = text.charAt(j);
				if (v == '\\' && j + 1 < n && (text.charAt(j + 1) == quote || text.charAt(j + 1) == '\\')) {
					value.append(text.charAt(j + 1));
					j += 2;
					continue;
				}
				if (v == quote) {
					if (quote == '"' && j + 1 < n && text.charAt(j + 1) == '"') {
						// Vanessa-удвоение кавычки внутри значения
						value.append('"');
						j += 2;
						continue;
					}
					closed = true;
					j++;
					break;
				}
				value.append(v);
				j++;
			}
			if (closed) {
				out.add(value.toString());
				i = j;
			} else {
				// незакрытая кавычка — пара не собралась,
				// сдвигаемся за открывающую кавычку и ищем следующую
				i++;
			}
		}
		return out;
	}

	private void extractParameters(String text, VanessaStep step) {
		// [rev2batch17] Извлечение параметров с учётом ЭКРАНИРОВАНИЯ кавычек.
		// Прежний паттерн ["']([^"']*)["'] обрезал значение по ПЕРВОЙ внутренней
		// кавычке: «я ввожу текст "ООО \"Новый Клиент\""` давал параметр «ООО \»
		// без хвоста (rev2batch16: усечённые наименования в трассе, ненадёжный
		// фолбэк по Наименованию). Поддержаны оба стиля экранирования:
		//  * Gherkin-стиль:   "ООО \"Новый Клиент\""  (обратный слэш экранирует кавычку,
		//    \\ — литеральный обратный слэш); экранированная кавычка разворачивается
		//    в обычный символ — дальше escapeBslString корректно удвоит её в BSL-литерале;
		//  * Vanessa-стиль:   "ООО ""Новый Клиент"""  (удвоение кавычки внутри значения).
		// Открывающая кавычка задаёт тип закрывающей: апострофы внутри "..." не рвут
		// значение (прежний паттерн рвал).
		for (String value : extractQuotedValues(text)) {
			step.addParameter(value);
		}
	}
}
