package ru.ozon.uitp.e2e.views;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.swt.widgets.Display;
import ru.ozon.uitp.e2e.launcher.LaunchMonitor;

/**
 * Потокобезопасный стор последнего результата прогона моста.
 * Поддерживает синхронное чтение и асинхронную подгрузку в фоновом Job.
 */
public final class BridgeResultStore {

	public interface Listener {
		void resultUpdated(BridgeResult result);
	}

	private static final String RESULT_PREFIX = "bridge-result-";
	private static final String RESULT_SUFFIX = ".json";

	private static final BridgeResultStore INSTANCE = new BridgeResultStore();
	private final List<Listener> listeners = new ArrayList<>();
	private volatile BridgeResult current;
	private volatile String requestedRunId;
	private volatile boolean latestByTime;

	private BridgeResultStore() {
	}

	public static BridgeResultStore get() {
		return INSTANCE;
	}

	public BridgeResult current() {
		return current;
	}

	/** runId последнего запрошенного прогона (из bridge-commands.json); {@code null}, если неизвестен. */
	public String requestedRunId() {
		return requestedRunId;
	}

	/** {@code true}, если показан последний по времени результат вместо запрошенного прогона. */
	public boolean isShowingLatestByTime() {
		return latestByTime;
	}

	public void set(BridgeResult result) {
		set(result, false);
	}

	private void set(BridgeResult result, boolean showingLatestByTime) {
		this.current = result;
		this.latestByTime = showingLatestByTime;
		List<Listener> copy;
		synchronized (listeners) {
			copy = new ArrayList<>(listeners);
		}
		if (copy.isEmpty()) {
			return;
		}
		// Bug 3: set() достигается и с UI-потока (BridgeRunner.dispatchToUI), и с фоновых Job
		// (reloadLatestFromOutDirAsync -> reloadLatestFromOutDir -> set()). Слушатели трогают SWT
		// (ResultsView StyledText, TestsView TreeViewer), что допустимо только на UI-потоке;
		// вызов с Job кидает "Invalid thread access" и роняет панель «Результаты». Диспетчеризуем
		// синхронно, если уже на UI-потоке, иначе переходим на него через asyncExec.
		Display display = Display.getDefault();
		if (display == null || display.isDisposed()) {
			return;
		}
		Runnable fire = () -> {
			for (Listener l : copy) {
				l.resultUpdated(result);
			}
		};
		if (Thread.currentThread() == display.getThread()) {
			fire.run();
		} else {
			display.asyncExec(fire);
		}
	}

	public void addListener(Listener l) {
		synchronized (listeners) {
			listeners.add(l);
		}
	}

	public void removeListener(Listener l) {
		synchronized (listeners) {
			listeners.remove(l);
		}
	}

	/**
	 * Асинхронно вычитывает последний результат в фоне, предотвращая подвисание UI.
	 */
	public void reloadLatestFromOutDirAsync(Consumer<BridgeResult> onComplete) {
		Job job = new Job("Specter: чтение последнего отчёта моста") {
			@Override
			protected IStatus run(IProgressMonitor monitor) {
				BridgeResult result = reloadLatestFromOutDir();
				Display display = Display.getDefault();
				if (display != null && !display.isDisposed()) {
					display.asyncExec(() -> {
						if (onComplete != null) {
							onComplete.accept(result);
						}
					});
				}
				return Status.OK_STATUS;
			}
		};
		job.setSystem(true);
		job.schedule();
	}

	/**
	 * Синхронная вычитка файла. Рекомендуется вызывать только из фоновых Job!
	 */
	public BridgeResult reloadLatestFromOutDir() {
		try {
			File outDir = LaunchMonitor.outDir();
			if (outDir == null || !outDir.isDirectory()) {
				return null;
			}
			String requested = readRequestedRunId(outDir);
			this.requestedRunId = requested;
			File target = null;
			if (requested != null && !requested.isEmpty()) {
				File expected = new File(outDir, RESULT_PREFIX + requested + RESULT_SUFFIX);
				if (expected.isFile()) {
					target = expected;
				}
			}
			boolean showingLatestByTime = true;
			if (target != null) {
				showingLatestByTime = false;
			} else {
				File[] files = outDir.listFiles((dir, name) ->
						name.startsWith(RESULT_PREFIX) && name.endsWith(RESULT_SUFFIX));
				if (files == null || files.length == 0) {
					return null;
				}
				target = files[0];
				for (File f : files) {
					if (f.lastModified() > target.lastModified()) {
						target = f;
					}
				}
			}
			String body = LaunchMonitor.readFileSafe(target);
			BridgeResult r = BridgeResult.parse(body, target);
			if (r != null) {
				if (requested != null && requested.equals(r.runId)) {
					showingLatestByTime = false;
				}
				set(r, showingLatestByTime);
			}
			return r;
		} catch (CoreException e) {
			return null;
		}
	}

	/** runId запрошенного прогона из bridge-commands.json; {@code null}, если файла нет/он битый. */
	private static String readRequestedRunId(File outDir) {
		File commands = LaunchMonitor.commandsFile(outDir);
		if (commands == null || !commands.isFile()) {
			return null;
		}
		return BridgeScenario.parseRunId(LaunchMonitor.readFileSafe(commands));
	}
}