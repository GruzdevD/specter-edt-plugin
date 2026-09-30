package ru.ozon.uitp.e2e.converter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Автономный прогон конвертации Vanessa -> BSL вне EDT (standalone runner).
 * Не использует OSGi/Activator: парсер + конвертер напрямую.
 *
 * Usage: ConvRunner &lt;featuresDir&gt; &lt;extensionProjectRoot&gt; [подстрока-фильтр пути фичи]
 *
 * Пишет src/CommonModules/&lt;Module&gt;/Module.bsl + &lt;Module&gt;.mdo.
 * Регистрацию в Configuration.mdo НЕ выполняет (модули уже зарегистрированы;
 * новые имена регистрируются вручную/EDT).
 */
public final class ConvRunner {

	private ConvRunner() {
	}

	public static void main(String[] args) throws Exception {
		if (args.length < 2) {
			System.err.println("Usage: ConvRunner <featuresDir> <extensionProjectRoot> [filter]");
			System.exit(2);
		}
		File featuresDir = new File(args[0]);
		File projectRoot = new File(args[1]);
		String filter = args.length > 2 ? args[2] : null;

		VanessaFeatureParser parser = new VanessaFeatureParser();
		VanessaToBslConverter converter = new VanessaToBslConverter();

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

		// Дедупликация имён модулей (как в VanessaConversionManager)
		Set<String> used = new HashSet<>();
		int converted = 0;
		int failed = 0;
		for (VanessaScenario scenario : scenarios) {
			String moduleName = ensureUnique(scenario.getTargetModuleName(), used);
			used.add(moduleName);
			File moduleDir = new File(commonModules, moduleName);
			moduleDir.mkdirs();
			try {
				String bsl = converter.generateBslModuleCode(scenario);
				writeFile(new File(moduleDir, "Module.bsl"), bsl);
				writeFile(new File(moduleDir, moduleName + ".mdo"), converter.generateMdoMetadata(moduleName));
				converted++;
			} catch (Exception e) {
				failed++;
				System.err.println("CONVERT ERROR [" + moduleName + "]: " + e.getMessage());
			}
		}
		System.out.println("features=" + featureFiles.size()
				+ " scenarios=" + scenarios.size()
				+ " converted=" + converted + " failed=" + failed);
		System.exit(failed == 0 ? 0 : 1);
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