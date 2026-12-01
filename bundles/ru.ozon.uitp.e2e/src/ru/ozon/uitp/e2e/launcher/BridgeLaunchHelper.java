package ru.ozon.uitp.e2e.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.debug.core.DebugPlugin;
import org.eclipse.debug.core.ILaunch;
import org.eclipse.debug.core.ILaunchConfiguration;
import org.eclipse.debug.core.ILaunchConfigurationType;
import org.eclipse.debug.core.ILaunchConfigurationWorkingCopy;
import org.eclipse.debug.core.ILaunchManager;
import org.eclipse.debug.ui.DebugUITools;
import com._1c.g5.v8.dt.launching.core.ILaunchConfigurationAttributes;
import ru.ozon.uitp.e2e.Activator;

/**
 * Хелпер программного запуска тонкого клиента 1С из EDT.
 * Оптимизирован для повторного использования копии конфигурации и гибкого сопоставления.
 */
public final class BridgeLaunchHelper {

	public static final String RUNTIME_CLIENT_TYPE_ID =
			"com._1c.g5.v8.dt.launching.core.RuntimeClient";
	public static final String DEFAULT_SOURCE_CONFIGURATION_NAME = "Тонкий клиент АУФ";
	public static final String LAUNCH_CONFIG_PROPERTY = "uitp.e2e.launchConfig";

	public static final String STARTUP_OPTION = "SPECTER_START_BRIDGE";
	public static final String STARTUP_OPTION_DELIM = "|";
	public static final String OUT_DIR_PARAM = "outDir=";

	public static final String OUT_DIR_PROPERTY = "uitp.e2e.outDir";
	public static final String USER_NAME_PROPERTY = "uitp.e2e.launchUser";
	public static final String USER_PASSWORD_PROPERTY = "uitp.e2e.launchPassword";

	private static final String PREFIX = "UITP - ";

	/** Имя файла полного конфига канала B в каталоге обмена прогона. */
	public static final String BRIDGE_CONFIG_FILE = "bridge-config.json";

	/** Порт TestClient/TESTMANAGER по умолчанию (канал B, ADR-009). */
	public static final int DEFAULT_TESTING_PORT = 4811;

	public static final String TESTING_PORT_PROPERTY = "uitp.e2e.testingPort";
	public static final String PLATFORM_PATH_PROPERTY = "uitp.e2e.platformPath";
	public static final String WS_URL_PROPERTY = "uitp.e2e.wsUrl";
	public static final String FEATURES_DIR_PROPERTY = "uitp.e2e.featuresDir";
	public static final String KILL_SCRIPT_PROPERTY = "uitp.e2e.killScript";

	private static final String DEFAULT_PLATFORM_PATH = "/opt/1cv8/8.3.27.1859/1cv8c";
	private static final String DEFAULT_WS_URL = "http://localhost:8314/";
	private static final String DEFAULT_FEATURES_DIR = "/Users/dmigruzdev/git/fom/features";
	private static final String DEFAULT_KILL_SCRIPT =
			"/Users/dmigruzdev/.1c-tools/spike-kill-testclient.sh";

	private BridgeLaunchHelper() {
	}

	private static IStatus error(String message) {
		return new Status(IStatus.ERROR, Activator.BUNDLE_ID, message);
	}

	/**
	 * Пишет полный конфиг канала B (bridge-config.json) в каталог обмена прогона.
	 * Схема атомарная, как у {@link LaunchMonitor#writeCommands}: .tmp + ATOMIC_MOVE.
	 * Пароль попадает только в файл каталога прогона (ADR-006, решение 12); BSL
	 * читает его и удаляет конфиг в teardown прогона.
	 *
	 * @param outDir   каталог обмена прогона (создаётся при отсутствии)
	 * @param user     пользователь ИБ контура (пусто — BSL применит дефолт)
	 * @param password пароль ИБ канала B (пусто — BSL откажется запускать TestClient)
	 * @param port     порт TESTMANAGER/TestClient; &lt;= 0 — порт по умолчанию
	 */
	public static void writeBridgeConfig(File outDir, String user, String password, int port)
			throws CoreException {
		if (!outDir.exists() && !outDir.mkdirs() && !outDir.exists()) {
			throw new CoreException(error("Не удалось создать каталог обмена моста: "
					+ outDir.getAbsolutePath()));
		}

		int testingPort = port > 0 ? port : testingPortFromProperty();
		String config = "{\n"
				+ "  \"platformPath\": \"" + jsonEscape(
						optionalProperty(PLATFORM_PATH_PROPERTY, DEFAULT_PLATFORM_PATH)) + "\",\n"
				+ "  \"port\": " + testingPort + ",\n"
				+ "  \"wsUrl\": \"" + jsonEscape(optionalProperty(WS_URL_PROPERTY, DEFAULT_WS_URL)) + "\",\n"
				+ "  \"user\": \"" + jsonEscape(user == null ? "" : user.trim()) + "\",\n"
				+ "  \"password\": \"" + jsonEscape(password == null ? "" : password) + "\",\n"
				+ "  \"featuresDir\": \"" + jsonEscape(
						optionalProperty(FEATURES_DIR_PROPERTY, DEFAULT_FEATURES_DIR)) + "\",\n"
				+ "  \"killScript\": \"" + jsonEscape(
						optionalProperty(KILL_SCRIPT_PROPERTY, DEFAULT_KILL_SCRIPT)) + "\"\n"
				+ "}\n";

		File tmp = new File(outDir, BRIDGE_CONFIG_FILE + ".tmp");
		File target = new File(outDir, BRIDGE_CONFIG_FILE);
		try {
			Files.write(tmp.toPath(), config.getBytes(StandardCharsets.UTF_8));
			Files.move(tmp.toPath(), target.toPath(),
					StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			throw new CoreException(new Status(IStatus.ERROR, Activator.BUNDLE_ID,
					"Не удалось записать конфиг канала B в " + target.getAbsolutePath(), e));
		}
	}

	private static int testingPortFromProperty() {
		String value = System.getProperty(TESTING_PORT_PROPERTY);
		if (value == null || value.isBlank()) {
			return DEFAULT_TESTING_PORT;
		}
		try {
			int port = Integer.parseInt(value.trim());
			return port > 0 ? port : DEFAULT_TESTING_PORT;
		} catch (NumberFormatException e) {
			return DEFAULT_TESTING_PORT;
		}
	}

	private static String optionalProperty(String property, String defaultValue) {
		String value = System.getProperty(property);
		return (value == null || value.isBlank()) ? defaultValue : value.trim();
	}

	private static String jsonEscape(String value) {
		StringBuilder sb = new StringBuilder(value.length() + 8);
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"':
					sb.append("\\\"");
					break;
				case '\\':
					sb.append("\\\\");
					break;
				case '\n':
					sb.append("\\n");
					break;
				case '\r':
					sb.append("\\r");
					break;
				case '\t':
					sb.append("\\t");
					break;
				default:
					if (c < 0x20) {
						sb.append(String.format("\\u%04x", (int) c));
					} else {
						sb.append(c);
					}
					break;
			}
		}
		return sb.toString();
	}

	private static String requiredProperty(String property, String what) throws CoreException {
		String value = System.getProperty(property);
		if (value == null || value.isBlank()) {
			throw new CoreException(error("Не задано системное свойство -D" + property
					+ " (" + what + "). Укажи его в среде EDT (eclipse.ini / -D)."));
		}
		return value.trim();
	}

	public static ILaunch launchClient(String mode, IProgressMonitor monitor) throws CoreException {
		ILaunchConfiguration source = findSourceConfiguration();

		String outDir = requiredProperty(OUT_DIR_PROPERTY, "каталог обмена моста");
		String user = requiredProperty(USER_NAME_PROPERTY, "пользователь ИБ для автовхода");
		String password = requiredProperty(USER_PASSWORD_PROPERTY, "пароль ИБ для автовхода");

		// 1.2 (решение 12): полный конфиг канала B для BSL-читателя. Пароль — только
		// в файле каталога прогона (в код и конфигурацию не попадает), удаляет teardown.
		writeBridgeConfig(new File(outDir), user, password, 0);

		String targetName = PREFIX + source.getName();
		ILaunchManager lm = DebugPlugin.getDefault().getLaunchManager();

		// Ищем существующую копию, чтобы не размножать конфигурации в workspace:
		ILaunchConfiguration existing = null;
		for (ILaunchConfiguration c : lm.getLaunchConfigurations()) {
			if (targetName.equals(c.getName())) {
				existing = c;
				break;
			}
		}

		ILaunchConfigurationWorkingCopy wc = (existing != null)
				? existing.getWorkingCopy()
				: source.copy(targetName);

		wc.setAttribute(ILaunchConfigurationAttributes.STARTUP_OPTION,
				STARTUP_OPTION + STARTUP_OPTION_DELIM + OUT_DIR_PARAM + outDir);
		wc.setAttribute(ILaunchConfigurationAttributes.LAUNCH_USER_NAME, user);
		wc.setAttribute(ILaunchConfigurationAttributes.LAUNCH_USER_PASSWORD, password);

		ILaunchConfiguration copy = wc.doSave();
		String want = copy.getName();

		DebugUITools.launch(copy, mode);

		// Ждём появления ILaunch с контролем отмены
		for (int i = 0; i < 15; i++) {
			if (monitor != null && monitor.isCanceled()) {
				return null;
			}
			for (ILaunch l : lm.getLaunches()) {
				String name = l.getLaunchConfiguration() != null
						? l.getLaunchConfiguration().getName() : null;
				if (want.equals(name)) {
					return l;
				}
			}
			try {
				Thread.sleep(200L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		return null;
	}

	public static ILaunchConfiguration findSourceConfiguration() throws CoreException {
		ILaunchManager lm = DebugPlugin.getDefault().getLaunchManager();
		ILaunchConfigurationType rtc = lm.getLaunchConfigurationType(RUNTIME_CLIENT_TYPE_ID);
		if (rtc == null) {
			throw new CoreException(error("Нет EDT-типа конфигурации RuntimeClient: " + RUNTIME_CLIENT_TYPE_ID));
		}

		ILaunchConfiguration[] configs = lm.getLaunchConfigurations(rtc);
		if (configs == null || configs.length == 0) {
			throw new CoreException(error("В проекте нет ни одной конфигурации типа RuntimeClient (1С)"));
		}

		// 1. Проверяем системное свойство
		String custom = System.getProperty(LAUNCH_CONFIG_PROPERTY);
		if (custom != null && !custom.isBlank()) {
			for (ILaunchConfiguration cfg : configs) {
				if (custom.trim().equals(cfg.getName())) return cfg;
			}
		}

		// 2. Ищем дефолтное имя «Тонкий клиент АУФ»
		for (ILaunchConfiguration cfg : configs) {
			if (DEFAULT_SOURCE_CONFIGURATION_NAME.equals(cfg.getName())) {
				return cfg;
			}
		}

		// 3. Fallback на первую доступную
		return configs[0];
	}
}