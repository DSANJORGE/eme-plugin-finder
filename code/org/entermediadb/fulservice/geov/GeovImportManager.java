package org.entermediadb.fulservice.geov;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.fulservice.geov.GeovClient.GeovException;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.data.Searcher;

/**
 * Asks GeoVictoria for the attendance Excel (AttendanceBook, all users), waits for it, and keeps the
 * .xlsx on disk. Records one fsejecucionfuente row per run (same lifecycle as SclImportManager).
 *
 * The saved sheet is then read into the attendance tables by GeovAttendanceImporter.
 */
public class GeovImportManager
{
	private static final Log log = LogFactory.getLog(GeovImportManager.class);
	public static final String JOB_ID = "geov_sync";
	public static final ZoneId ZONE = ZoneId.of("America/Santiago");
	protected static final DateTimeFormatter GV_DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
	protected static final long POLL_MS = 5000;
	protected static final long MAX_WAIT_MS = 10 * 60 * 1000;
	protected static final ReentrantLock LOCK = new ReentrantLock();
	/** One-shot date range set by "import now" and consumed by the next run (scheduled runs use today) */
	protected static final java.util.concurrent.atomic.AtomicReference<LocalDate[]> PENDING_RANGE = new java.util.concurrent.atomic.AtomicReference<>();

	public static void setPendingRange(LocalDate inFrom, LocalDate inTo)
	{
		PENDING_RANGE.set(inFrom == null ? null : new LocalDate[] { inFrom, inTo == null ? inFrom : inTo });
	}

	/** @return {from, to} or null; clears it */
	public static LocalDate[] takePendingRange()
	{
		return PENDING_RANGE.getAndSet(null);
	}

	protected final MediaArchive fieldArchive;
	protected GeovClient fieldClient;

	public GeovImportManager(MediaArchive inArchive)
	{
		fieldArchive = inArchive;
		fieldClient = new GeovClient(sessionFile(inArchive));
	}

	public void setClient(GeovClient inClient)
	{
		fieldClient = inClient;
	}

	public static boolean isRunning()
	{
		return LOCK.isLocked();
	}

	public interface Progress
	{
		void log(String inType, String inMessage);
	}

	/** Root of all GeoVictoria captures: <webapp>/WEB-INF/data/<catalogid>/geov-raw */
	public static File rawRoot(MediaArchive inArchive)
	{
		String path = "/WEB-INF/data/" + inArchive.getCatalogId() + "/geov-raw";
		return new File(inArchive.getPageManager().getRepository().getStub(path).getAbsolutePath());
	}

	/** Operator-provided gvportal session cookie (see FulserviceGeovModule.session) */
	public static File sessionFile(MediaArchive inArchive)
	{
		return new File(rawRoot(inArchive), ".session");
	}

	/**
	 * @param inFrom first day (null = today, America/Santiago)
	 * @param inTo last day (null = inFrom)
	 * @return the closed fsejecucionfuente row, or null when another import already holds the lock
	 */
	public Data runImport(String inRunType, String inAgentJobId, String inActor, LocalDate inFrom, LocalDate inTo, Progress inProgress)
	{
		if (!LOCK.tryLock())
		{
			inProgress.log("warning", "Another GeoVictoria import is already running; skipping");
			return null;
		}
		try
		{
			LocalDate from = inFrom == null ? LocalDate.now(ZONE) : inFrom;
			LocalDate to = inTo == null ? from : inTo;
			return doImport(inRunType, inAgentJobId, inActor, from, to, inProgress);
		}
		finally
		{
			LOCK.unlock();
		}
	}

	/** Layout: geov-raw/<yyyy-MM>/geov_asistencia_<yyyyMMdd-HHmmss>_<runid>.xlsx. Captures are never deleted by the importer. */
	protected File rawFile(Date inStarted, String inRunId)
	{
		String month = new SimpleDateFormat("yyyy-MM").format(inStarted);
		String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(inStarted);
		File dir = new File(rawRoot(fieldArchive), month);
		dir.mkdirs();
		return new File(dir, "geov_asistencia_" + stamp + "_" + inRunId + ".xlsx");
	}

	/** Writes to a temp file then renames, so a crash never leaves a half-written capture under the final name */
	protected static void writeAtomic(File inFile, byte[] inBody) throws java.io.IOException
	{
		java.nio.file.Path tmp = java.nio.file.Path.of(inFile.getPath() + ".part");
		Files.write(tmp, inBody);
		Files.move(tmp, inFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
	}

	protected Data doImport(String inRunType, String inAgentJobId, String inActor, LocalDate inFrom, LocalDate inTo, Progress inProgress)
	{
		Searcher runs = fieldArchive.getSearcher("fsejecucionfuente");
		Searcher raws = fieldArchive.getSearcher("fsregistrocrudo");
		String range = GV_DATE.format(inFrom) + " - " + GV_DATE.format(inTo);

		Date started = new Date();
		MultiValued run = (MultiValued) runs.createNewData();
		run.setId("geov-" + new SimpleDateFormat("yyyyMMddHHmmss").format(started) + "-" + UUID.randomUUID().toString().substring(0, 6));
		run.setValue("fstenant", "fulservice");
		run.setValue("fssistemafuente", "geovictoria");
		run.setValue("fsrutafuente", "web_export");
		run.setValue("fstipoejecucion", inRunType);
		run.setValue("fsstartedat", started);
		run.setValue("fsestadoejecucion", "running");
		run.setValue("fsagentjob", inAgentJobId);
		run.setValue("fscorrelationid", run.getId());
		run.setValue("fstipoactor", inActor == null ? "agent" : "human");
		run.setValue("fsactorref", "geovSyncSkill");
		run.setValue("datecreated", started);
		runs.saveData(run);
		inProgress.log("info", "Started GeoVictoria " + inRunType + " import " + run.getId() + " for " + range);

		long read = 0, written = 0, rejected = 0;
		String status = "success";
		String errorCode = null, errorDetail = null;
		try
		{
			// 1. ask for the report: exactly one GenerateReport per run
			String guid = fieldClient.generateReport(range);
			inProgress.log("info", "Report requested (guid " + guid + ")");

			// 2. poll until ready
			String token = waitForReport(guid, inProgress);

			// 3. download and keep the raw file BEFORE anything else interprets it
			byte[] body = fieldClient.download(token);
			File file = rawFile(started, run.getId());
			writeAtomic(file, body);
			String hash = sha256(body);
			inProgress.log("info", "Saved " + file.getName() + " (" + body.length + " bytes, sha256 " + hash.substring(0, 12) + ")");

			// 4. redacted record of the capture (file metadata only, no worker data)
			JSONObject safe = new JSONObject();
			safe.put("file", file.getName());
			safe.put("path", file.getAbsolutePath());
			safe.put("size", body.length);
			safe.put("dateRange", range);
			safe.put("reportGuid", guid);
			MultiValued raw = (MultiValued) raws.createNewData();
			raw.setId(run.getId() + "-file");
			raw.setValue("fstenant", "fulservice");
			raw.setValue("fssistemafuente", "geovictoria");
			raw.setValue("fsejecucionfuente", run.getId());
			raw.setValue("fsrecordtype", "punch_export");
			raw.setValue("fsexternalid", "attendancebook:" + inFrom + ":" + inTo + ":" + hash);
			raw.setValue("fspayloadjson", safe.toJSONString());
			raw.setValue("filehash", hash);
			raw.setValue("fsclasificacion", "restricted");
			raw.setValue("fsredacted", true);
			raw.setValue("fsingestedat", started);
			raw.setValue("datecreated", started);
			raws.saveData(raw);
			// 5. read the sheet into the attendance tables (the file stays on disk whatever happens)
			GeovAttendanceImporter.Stats st = new GeovAttendanceImporter(fieldArchive).importFile(body, "xlsx", run.getId(), raw.getId());
			read = st.rowsRead;
			written = st.workerDays;
			rejected = st.rowsRejected;
			run.setValue("fsrecordcounts", st.toJson().toJSONString());
			inProgress.log("info", "Read " + st.rowsRead + " rows: " + st.workerDays + " worker-days, " + st.workers + " workers (" + st.matchedWorkers + " matched to BUK), "
					+ st.groups + " groups (" + st.unmappedGroups + " without cost center), " + st.anomaliesCreated + " new anomalies");
		}
		catch (GeovAttendanceImporter.ImportException ex)
		{
			status = "failed";
			errorCode = ex.getCode();
			errorDetail = ex.getMessage();
			inProgress.log("error", "File saved but not read: " + ex.getCode() + " - " + ex.getMessage());
		}
		catch (GeovException ex)
		{
			status = "failed";
			errorCode = ex.getCode();
			errorDetail = ex.getMessage();
			inProgress.log("error", "Import stopped: " + ex.getCode() + " - " + ex.getMessage());
		}
		catch (Exception ex)
		{
			status = "failed";
			errorCode = "internal";
			errorDetail = ex.getClass().getSimpleName() + ": " + ex.getMessage();
			log.error("GeoVictoria import failed", ex);
			inProgress.log("error", "Import failed: " + errorDetail);
		}

		Date finished = new Date();
		run.setValue("fsfinishedat", finished);
		run.setValue("fssourceasof", finished);
		run.setValue("fsperiod", inFrom.toString().substring(0, 7));
		run.setValue("fsestadoejecucion", status);
		run.setValue("fsrecordsread", read);
		run.setValue("fsrecordswritten", written);
		run.setValue("fsrecordsrejected", rejected);
		run.setValue("fserrorcode", errorCode);
		run.setValue("fserrordetail", errorDetail);
		runs.saveData(run);
		inProgress.log("failed".equals(status) ? "error" : "success", "Finished: " + status);
		return run;
	}

	/** @return the encrypted download token once percentage reaches 100 */
	protected String waitForReport(String inGuid, Progress inProgress) throws GeovException
	{
		long t0 = System.currentTimeMillis();
		double lastLogged = -1;
		while (System.currentTimeMillis() - t0 < MAX_WAIT_MS)
		{
			GeovClient.sleep(POLL_MS);
			JSONObject st = fieldClient.checkStatus(inGuid);
			double pct = st.get("percentage") instanceof Number ? ((Number) st.get("percentage")).doubleValue() : 0;
			Object url = st.get("url");
			if (pct < 0)
			{
				throw new GeovException("generation_failed", "GeoVictoria reported the report generation failed");
			}
			if (pct >= 100 && url != null && !url.toString().isBlank())
			{
				inProgress.log("info", "Report ready after " + (System.currentTimeMillis() - t0) / 1000 + "s");
				return url.toString();
			}
			if (pct != lastLogged)
			{
				inProgress.log("info", "Generating... " + Math.round(pct) + "%");
				lastLogged = pct;
			}
		}
		throw new GeovException("timeout", "Report not ready after " + MAX_WAIT_MS / 60000 + " min");
	}

	protected static String sha256(byte[] inBytes) throws Exception
	{
		StringBuilder sb = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-256").digest(inBytes))
		{
			sb.append(String.format("%02x", b));
		}
		return sb.toString();
	}
}
