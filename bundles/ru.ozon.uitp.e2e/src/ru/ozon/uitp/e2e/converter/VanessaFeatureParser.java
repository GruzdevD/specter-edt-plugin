package ru.ozon.uitp.e2e.converter;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Парсер файлов сценариев Vanessa Automation (.feature / Gherkin).
 * Поддерживает ключевые слова на русском и английском языках, теги, параметры и шаги.
 */
public class VanessaFeatureParser {

	private static final Pattern FEATURE_PATTERN = Pattern.compile("^\\s*(?:Функционал|Функция|Свойство|Feature)\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern SCENARIO_PATTERN = Pattern.compile("^\\s*(?:Сценарий|Структура сценария|Scenario|Scenario Outline)\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern OUTLINE_PATTERN = Pattern.compile("^\\s*(?:Структура сценария|Scenario Outline)\\s*:", Pattern.CASE_INSENSITIVE);
	private static final Pattern CONTEXT_PATTERN = Pattern.compile("^\\s*(?:Контекст|Background)\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern VARIABLES_PATTERN = Pattern.compile("^\\s*Переменные\\s*:\\s*(.*)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern EXAMPLES_PATTERN = Pattern.compile("^\\s*(?:Примеры|Examples)\\s*:.*$", Pattern.CASE_INSENSITIVE);
	private static final Pattern VARIABLE_LINE_PATTERN = Pattern.compile("^\\s*([\\p{L}_][\\p{L}0-9_]*)\\s*=\\s*(.*)$");
	private static final Pattern DO_N_TIMES_PATTERN = Pattern.compile("(?ui)^(?:я\\s+)?делаю\\s+.+?\\s+раз(?:а)?\\b.*$");
	private static final Pattern TAG_PATTERN = Pattern.compile("@([\\w\\-]+)");
	private static final Pattern STEP_PATTERN = Pattern.compile("^\\s*(Дано|Когда|Тогда|И|Но|Given|When|Then|And|But)\\s+(.*)$", Pattern.CASE_INSENSITIVE);

	private static final int MODE_NORMAL = 0;
	private static final int MODE_CONTEXT = 1;
	private static final int MODE_VARIABLES = 2;
	private static final int MODE_EXAMPLES = 3;
	private static final int MODE_CONTEXT_IGNORED = 4;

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

		List<VanessaStep> contextSteps = new ArrayList<>();
		boolean contextSeen = false;
		Map<String, String> fileVariables = new LinkedHashMap<>();
		int mode = MODE_NORMAL;
		int fileContextAfter = 0;
		int fileSecondContext = 0;
		int fileVariableTables = 0;
		int fileVariableDuplicates = 0;
		int fileOutlineBlocks = 0;
		int droppedBeforeScenario = 0;

		try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
			String line;
			int lineNum = 0;

			while ((line = reader.readLine()) != null) {
				lineNum++;
				String trimmed = line.trim();

				if (trimmed.isEmpty()) {
					if (mode == MODE_CONTEXT || mode == MODE_VARIABLES || mode == MODE_CONTEXT_IGNORED) {
						mode = MODE_NORMAL;
					}
					continue;
				}
				if (trimmed.startsWith("#")) {
					continue;
				}
				if (docstring) {
					if (trimmed.startsWith("\"\"\"")) {
						docstring = false;
						docstringPending = true;
						attachPendingDocstring(lastStep(currentScenario));
					} else {
						docstringLines.add(line);
					}
					continue;
				}

				if (trimmed.startsWith("@")) {
					Matcher tagMatcher = TAG_PATTERN.matcher(trimmed);
					while (tagMatcher.find()) {
						currentTags.add(tagMatcher.group(1));
					}
					if (mode == MODE_EXAMPLES) {
						mode = MODE_NORMAL;
					}
					continue;
				}

				Matcher featureMatcher = FEATURE_PATTERN.matcher(line);
				if (featureMatcher.find()) {
					featureName = featureMatcher.group(1).trim();
					mode = MODE_NORMAL;
					continue;
				}

				if (trimmed.startsWith("*") && trimmed.length() > 1) {
					currentSection = trimmed.substring(1).trim();
					continue;
				}

				Matcher contextMatcher = CONTEXT_PATTERN.matcher(line);
				if (contextMatcher.find()) {
					if (currentScenario != null) {
						currentScenario.addContextAfterScenario();
						mode = MODE_CONTEXT_IGNORED;
					} else if (contextSeen) {
						fileSecondContext++;
						mode = MODE_CONTEXT_IGNORED;
					} else {
						contextSeen = true;
						mode = MODE_CONTEXT;
					}
					continue;
				}

				Matcher variablesMatcher = VARIABLES_PATTERN.matcher(line);
				if (variablesMatcher.find()) {
					mode = MODE_VARIABLES;
					continue;
				}

				Matcher examplesMatcher = EXAMPLES_PATTERN.matcher(line);
				if (examplesMatcher.find()) {
					if (currentScenario != null) {
						currentScenario.addOutlineBlock();
					} else {
						fileOutlineBlocks++;
					}
					mode = MODE_EXAMPLES;
					continue;
				}

				Matcher scenarioMatcher = SCENARIO_PATTERN.matcher(line);
				if (scenarioMatcher.find()) {
					String scenarioName = scenarioMatcher.group(1).trim();
					currentScenario = new VanessaScenario(featureName, scenarioName, file);
					if (OUTLINE_PATTERN.matcher(line).find()) {
						currentScenario.setOutline(true);
					}
					for (String tag : currentTags) {
						currentScenario.addTag(tag);
					}
					currentTags.clear();
					for (VanessaStep contextStep : contextSteps) {
						currentScenario.addStep(contextStep);
					}
					for (Map.Entry<String, String> e : fileVariables.entrySet()) {
						currentScenario.putVariable(e.getKey(), e.getValue());
					}
					scenarios.add(currentScenario);
					currentSection = null;
					mode = MODE_NORMAL;
					continue;
				}

				if (mode == MODE_EXAMPLES) {
					continue;
				}

				if (mode == MODE_VARIABLES) {
					if (trimmed.startsWith("|")) {
						if (currentScenario != null) {
							currentScenario.addVariableTable();
						} else {
							fileVariableTables++;
						}
						continue;
					}
					Matcher variableMatcher = VARIABLE_LINE_PATTERN.matcher(line);
					if (variableMatcher.find()) {
						String name = variableMatcher.group(1).trim();
						String value = stripQuotes(variableMatcher.group(2).trim());
						if (currentScenario != null) {
							if (currentScenario.putVariable(name, value)) {
								currentScenario.addVariableDuplicate();
							}
						} else {
							if (fileVariables.containsKey(name)) {
								fileVariableDuplicates++;
							}
							fileVariables.put(name, value);
						}
						continue;
					}
					if (currentScenario != null) {
						currentScenario.addParserDroppedLine();
					} else {
						droppedBeforeScenario++;
					}
					continue;
				}

				if (mode == MODE_CONTEXT || mode == MODE_CONTEXT_IGNORED) {
					VanessaStep contextStep = tryParseStep(line, lineNum);
					if (contextStep != null) {
						if (mode == MODE_CONTEXT) {
							contextSteps.add(contextStep);
						} else if (currentScenario != null) {
							currentScenario.addParserDroppedLine();
						} else {
							droppedBeforeScenario++;
						}
						continue;
					}
					if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
						if (mode == MODE_CONTEXT && !contextSteps.isEmpty()) {
							contextSteps.get(contextSteps.size() - 1).addTableRow(trimmed);
						} else if (currentScenario != null) {
							currentScenario.addParserDroppedLine();
						} else {
							droppedBeforeScenario++;
						}
						continue;
					}
					VanessaStep.BlockType ignoredBlock = detectBlock(trimmed);
					if (ignoredBlock != VanessaStep.BlockType.NONE) {
						if (currentScenario != null) {
							currentScenario.addParserDroppedLine();
						} else {
							droppedBeforeScenario++;
						}
					}
					continue;
				}

				if (currentScenario != null) {
					if (trimmed.startsWith("\"\"\"")) {
						if (docstring) {
							docstring = false;
							docstringPending = true;
							attachPendingDocstring(lastStep(currentScenario));
						} else {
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

					VanessaStep step = tryParseStep(line, lineNum);
					if (step != null) {
						currentScenario.addStep(step);
					} else if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
						if (!currentScenario.getSteps().isEmpty()) {
							VanessaStep lastStep = currentScenario.getSteps().get(currentScenario.getSteps().size() - 1);
							lastStep.addTableRow(trimmed);
						}
					} else {
						VanessaStep.BlockType block = detectBlock(trimmed);
						if (block != VanessaStep.BlockType.NONE) {
							VanessaStep blockStep = makeBlockStep(block, trimmed, lineNum);
							blockStep.setIndent(indentOf(line));
							blockStep.setSection(currentSection);
							currentScenario.addStep(blockStep);
						} else {
							currentScenario.addParserDroppedLine();
						}
					}
				} else {
					droppedBeforeScenario++;
				}
			}
		}

		if (!scenarios.isEmpty()) {
			VanessaScenario first = scenarios.get(0);
			for (int i = 0; i < fileContextAfter; i++) {
				first.addContextAfterScenario();
			}
			for (int i = 0; i < fileSecondContext; i++) {
				first.addSecondContext();
			}
			for (int i = 0; i < fileVariableTables; i++) {
				first.addVariableTable();
			}
			for (int i = 0; i < fileVariableDuplicates; i++) {
				first.addVariableDuplicate();
			}
			for (int i = 0; i < fileOutlineBlocks; i++) {
				first.addOutlineBlock();
			}
			for (int i = 0; i < droppedBeforeScenario; i++) {
				first.addParserDroppedLine();
			}
		}

		return scenarios;
	}

	private VanessaStep tryParseStep(String line, int lineNum) {
		Matcher stepMatcher = STEP_PATTERN.matcher(line);
		if (!stepMatcher.find()) {
			return null;
		}
		String keyword = stepMatcher.group(1).toLowerCase();
		String stepText = stepMatcher.group(2).trim();
		VanessaStep step = new VanessaStep(mapStepType(keyword), stepText, lineNum);
		step.setIndent(indentOf(line));
		step.setSection(currentSection);
		extractParameters(stepText, step);
		if (DO_N_TIMES_PATTERN.matcher(stepText).find()) {
			step.setBlockType(VanessaStep.BlockType.DO_N_TIMES);
		}
		return step;
	}

	private static String stripQuotes(String value) {
		if (value == null) {
			return "";
		}
		String t = value.trim();
		if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
			return t.substring(1, t.length() - 1);
		}
		if (t.endsWith(";")) {
			t = t.substring(0, t.length() - 1).trim();
			if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
				return t.substring(1, t.length() - 1);
			}
		}
		return t;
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
		String t = trimmed.trim().toLowerCase();
		if (t.startsWith("если ") || t.startsWith("если'") || t.startsWith("\"если")) {
			return VanessaStep.BlockType.IF;
		}
		if (t.startsWith("иначеесли") || t.startsWith("иначесли") || t.startsWith("иначе если")
				|| t.startsWith("elseif") || t.startsWith("else if")) {
			return VanessaStep.BlockType.ELSE_IF;
		}
		if (t.startsWith("иначе")) {
			return VanessaStep.BlockType.ELSE;
		}
		if (t.startsWith("конецесли") || t.startsWith("конец если")) {
			return VanessaStep.BlockType.END_IF;
		}
		if (t.startsWith("конецпока") || t.startsWith("конец пока")
				|| t.startsWith("конеццикла") || t.startsWith("конец цикла")) {
			return VanessaStep.BlockType.END_WHILE;
		}
		if (t.startsWith("конецпопытки") || t.startsWith("конец попытки")) {
			return VanessaStep.BlockType.END_TRY;
		}
		if (t.equals("попытка") || t.startsWith("попытка;") || t.startsWith("попытка ")) {
			return VanessaStep.BlockType.TRY;
		}
		if (t.equals("исключение") || t.startsWith("исключение;") || t.startsWith("исключение ")) {
			return VanessaStep.BlockType.EXCEPT;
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
