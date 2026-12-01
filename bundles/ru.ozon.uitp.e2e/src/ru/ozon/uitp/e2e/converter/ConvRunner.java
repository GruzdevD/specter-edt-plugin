package ru.ozon.uitp.e2e.converter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Автономный прогон конвертации Vanessa -> BSL вне EDT (standalone runner).
 * Не использует OSGi/Activator: парсер + конвертер напрямую — ЕДИНАЯ реализация
 * генератора с плагином (VanessaConversionManager использует тот же
 * VanessaToBslConverter/VanessaFeatureParser) [rev2f1].
 *
 * Usage: ConvRunner [--strict] &lt;featuresDir&gt; &lt;extensionProjectRoot&gt; [подстрока-фильтр пути фичи] [mode]
 *
 * mode:
 *   scenario (по умолчанию) — схема «1 сценарий = 1 модуль» СП_Тест_&lt;Сценарий&gt;_Клиент;
 *   feature                 — схема «МОДУЛЬ=ФИЧА» [rev2f1]: СП_Тест_&lt;ИмяФичи&gt;_Клиент
 *                             с методами-сценариями Тест_&lt;N&gt;_&lt;краткое_имя&gt;.
 *
 * Пишет src/CommonModules/&lt;Module&gt;/Module.bsl + &lt;Module&gt;.mdo.
 * Регистрацию в Configuration.mdo НЕ выполняет (модули уже зарегистрированы;
 * новые имена регистрируются вручную/EDT).
 */
public final class ConvRunner {

	private ConvRunner() {
	}

	public static void main(String[] args) throws Exception {
		boolean strict = false;
		List<String> positional = new ArrayList<>();
		for (String arg : args) {
			if ("--strict".equals(arg)) {
				strict = true;
			} else {
				positional.add(arg);
			}
		}
		if (positional.size() < 2) {
			System.err.println("Usage: ConvRunner [--strict] <featuresDir> <extensionProjectRoot> [filter] [scenario|feature]");
			System.exit(2);
		}
		File featuresDir = new File(positional.get(0));
		File projectRoot = new File(positional.get(1));
		String filter = positional.size() > 2 && !positional.get(2).isEmpty() ? positional.get(2) : null;
		String mode = positional.size() > 3 ? positional.get(3).toLowerCase() : "scenario";
		boolean featureMode = "feature".equals(mode);

		VanessaFeatureParser parser = new VanessaFeatureParser();
		VanessaToBslConverter converter = new VanessaToBslConverter();
		converter.setStrict(strict);

		List<File> featureFiles = new ArrayList<>();
		collectFeatures(featuresDir, featureFiles);
		List<VanessaScenario> scenarios = new ArrayList<>();
		for (File f : featureFiles) {
			if (filter != null && !f.getAbsolutePath().contains(filter)) {
				continue;
			}
			try {
				scenarios.addAll(parser.parseFeatureFile(f));
			} catch (Exception e) {
				System.err.println("PARSE ERROR: " + f.getAbsolutePath() + ": " + e.getMessage());
			}
		}

		// Реестр макросов: имя сценария -> сценарий (как в VanessaConversionManager)
		Map<String, VanessaScenario> macroRegistry = new HashMap<>();
		for (VanessaScenario sc : scenarios) {
			String key = sc.getScenarioName() == null ? "" : sc.getScenarioName().toLowerCase().trim();
			if (!key.isEmpty()) {
				macroRegistry.put(key, sc);
			}
		}
		converter.setMacroRegistry(macroRegistry);

		File commonModules = new File(projectRoot, "src/CommonModules");
		if (!commonModules.exists()) {
			throw new IOException("Нет каталога: " + commonModules);
		}

		VanessaConversionReport total = new VanessaConversionReport();
		int converted = 0;
		int failed = 0;
		if (featureMode) {
			// Схема «МОДУЛЬ=ФИЧА»: группировка сценариев по файлу-фиче (порядок сохранён).
			// Имена CommonModule уникальны в конфигурации целиком — дедуплицируем в прогоне.
			Map<File, List<VanessaScenario>> byFeature = new LinkedHashMap<>();
			for (VanessaScenario sc : scenarios) {
				byFeature.computeIfAbsent(sc.getSourceFile(), k -> new ArrayList<>()).add(sc);
			}
			Set<String> usedModuleNames = new HashSet<>();
			for (Map.Entry<File, List<VanessaScenario>> e : byFeature.entrySet()) {
				String featureBase = e.getKey().getName().replaceFirst("[.][^.]+$", "");
				// [rev2f1] Имя модуля фичи — единая функция конвертера (валидный
				// идентификатор метаданных, лимит 64).
				String moduleName = ensureUnique(VanessaToBslConverter.featureModuleName(featureBase), usedModuleNames);
				usedModuleNames.add(moduleName);
				File moduleDir = new File(commonModules, moduleName);
				moduleDir.mkdirs();
				try {
					String bsl = converter.generateBslFeatureModuleCode(moduleName, e.getValue());
					writeFile(new File(moduleDir, "Module.bsl"), bsl);
					writeFile(new File(moduleDir, moduleName + ".mdo"), converter.generateMdoMetadata(moduleName));
					total.merge(converter.getLastReport());
					converted++;
				} catch (Exception ex) {
					failed++;
					System.err.println("CONVERT ERROR [" + moduleName + "]: " + ex.getMessage());
				}
			}
		} else {
			// Дедупликация имён модулей (как в VanessaConversionManager)
			Set<String> used = new HashSet<>();
			for (VanessaScenario scenario : scenarios) {
				String moduleName = ensureUnique(scenario.getTargetModuleName(), used);
				used.add(moduleName);
				File moduleDir = new File(commonModules, moduleName);
				moduleDir.mkdirs();
				try {
					String bsl = converter.generateBslModuleCode(scenario);
					writeFile(new File(moduleDir, "Module.bsl"), bsl);
					writeFile(new File(moduleDir, moduleName + ".mdo"), converter.generateMdoMetadata(moduleName));
					total.merge(converter.getLastReport());
					converted++;
				} catch (Exception e) {
					failed++;
					System.err.println("CONVERT ERROR [" + moduleName + "]: " + e.getMessage());
				}
			}
		}
		String stats = "mode=" + mode
				+ " features=" + featureFiles.size()
				+ " scenarios=" + scenarios.size()
				+ " converted=" + converted + " failed=" + failed;
		System.out.println(stats);
		System.out.println("=== Отчёт конвертера ===");
		for (String line : total.stdoutLines()) {
			System.out.println(line);
		}
		boolean strictFailed = strict && total.hasStrictViolations();
		if (strict) {
			System.out.println(strictFailed ? "STRICT: FAILED" : "STRICT: OK");
		}
		System.exit(failed == 0 && !strictFailed ? 0 : 1);
	}

	private static void collectFeatures(File dir, List<File> out) {
		File[] files = dir.listFiles();
		if (files == null) {
			return;
		}
		for (File f : files) {
			if (f.isDirectory()) {
				if (!f.getName().startsWith(".") && !f.getName().equalsIgnoreCase("node_modules")) {
					collectFeatures(f, out);
				}
			} else if (f.getName().toLowerCase().endsWith(".feature")) {
				out.add(f);
			}
		}
	}

	private static String ensureUnique(String base, Set<String> used) {
		String name = base;
		int i = 2;
		while (used.contains(name)) {
			name = base + "_" + i;
			i++;
		}
		return name;
	}

	private static void writeFile(File file, String content) throws IOException {
		Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
	}
}
