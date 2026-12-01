package ru.ozon.uitp.e2e.converter;

import java.util.ArrayList;
import java.util.List;

/**
 * Модель отдельного шага сценария Vanessa Automation.
 */
public class VanessaStep {

	public enum StepType {
		GIVEN("Дано"),
		WHEN("Когда"),
		THEN("Тогда"),
		AND("И"),
		BUT("Но");

		private final String keyword;

		StepType(String keyword) {
			this.keyword = keyword;
		}

		public String getKeyword() {
			return keyword;
		}
	}

	/**
	 * Вид блочного маркера в сценарии (для раскрытия макросов на уровне конвертера).
	 * Обычные шаги имеют NONE. Маркеры Если/ИначеЕсли/Иначе/КонецЕсли/Пока не являются
	 * действиями — это структурная разметка, которую сохраняет парсер, чтобы
	 * конвертер мог разрешить условную ветвь константой (значение параметра макроса)
	 * или отрендерить честный рантайм-оператор Если.
	 */
	public enum BlockType {
		NONE,
		IF,
		/** Ветка цепочки «ИначеЕсли … Тогда» (C1): проверяется ДО «Иначе» парсером. */
		ELSE_IF,
		ELSE,
		END_IF,
		WHILE,
		END_WHILE,
		TRY,
		EXCEPT,
		END_TRY,
		DO_N_TIMES
	}

	private StepType type;
	private String rawText;
	private String normalizedText;
	private List<String> parameters = new ArrayList<>();
	private List<String> tableRows = new ArrayList<>();
	private int lineNumber;
	private BlockType blockType = BlockType.NONE;

	/**
	 * Отступ строки шага в .feature (ведущие пробелы, табуляция = 4 пробела).
	 * Vanessa-семантика условных блоков без «КонецЕсли»: тело «Если…Тогда» закрывается
	 * первым шагом/маркером с отступом не глубже отступа самого «Если» (dedent).
	 * 0 = отступ не определён (шаг построен программно) — тогда конвертер применяет
	 * прежнюю логику без учёта отступов.
	 */
	private int indent;

	/**
	 * Docstring-блок шага («"""bsl … """»): текст встроенного кода, прикреплённого
	 * к шагу (например «я выполняю код встроенного языка на сервере без контекста»).
	 * Строки docstring не протекают в поток шагов/таблиц/блочных маркеров.
	 */
	private String codeBlock;

	/**
	 * [rev2f1] Имя секции сценария Vanessa (маркер «* Имя секции» в .feature, например
	 * «Загрузка пакета первичных документов»). null — шаг до первой секции.
	 * Используется конвертером для опускания канало-B секций при раскрытии макросов.
	 */
	private String section;

	public VanessaStep(StepType type, String rawText, int lineNumber) {
		this.type = type;
		this.rawText = rawText;
		this.normalizedText = rawText != null ? rawText.trim() : "";
		this.lineNumber = lineNumber;
	}

	public StepType getType() {
		return type;
	}

	public void setType(StepType type) {
		this.type = type;
	}

	public String getRawText() {
		return rawText;
	}

	public String getNormalizedText() {
		return normalizedText;
	}

	public int getLineNumber() {
		return lineNumber;
	}

	public int getIndent() {
		return indent;
	}

	public void setIndent(int indent) {
		this.indent = indent;
	}

	public List<String> getParameters() {
		return parameters;
	}

	public void addParameter(String parameter) {
		this.parameters.add(parameter);
	}

	public List<String> getTableRows() {
		return tableRows;
	}

	public void addTableRow(String row) {
		this.tableRows.add(row);
	}

	public BlockType getBlockType() {
		return blockType;
	}

	public void setBlockType(BlockType blockType) {
		this.blockType = blockType;
	}

	public String getCodeBlock() {
		return codeBlock;
	}

	public void setCodeBlock(String codeBlock) {
		this.codeBlock = codeBlock;
	}

	/** Есть ли у шага прикреплённый docstring-код («"""bsl … """»). */
	public boolean hasCodeBlock() {
		return codeBlock != null && !codeBlock.isEmpty();
	}

	/** Имя секции сценария («* Имя секции») либо null (до первой секции). [rev2f1] */
	public String getSection() {
		return section;
	}

	public void setSection(String section) {
		this.section = section;
	}
}
