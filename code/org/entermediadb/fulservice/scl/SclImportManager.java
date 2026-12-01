package org.entermediadb.fulservice.scl;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.fulservice.scl.SclClient.SclException;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.data.Searcher;
import org.openedit.hittracker.HitTracker;

/**
 * One SCL run: fetches the tablero, every rejected document behind it (Detalle list + VERIFICACION modal) and
 * "Mis Vencimientos", keeps every raw response on disk, parses them, and records one fsejecucionfuente row
 * (same lifecycle as BukImportManager). Each response is saved before it is parsed, so a changed page layout
 * never loses the capture and the folder can be re-parsed later.
 *
 * Writes: fsdecisionportal (one row per rejected document slot and verification), fsvencimientoportal (documents
 * about to expire), fscriteriorechazo (new criteria only, as pendiente), fsregistrocrudo (redacted capture record).
 * Rows seen again in a later run are updated in place (same id) with the new fscheckedat, so "currently rejected"
 * is: fscheckedat on or after the start of the last successful run.
 */
public class SclImportManager
{
	private static final Log log = LogFactory.getLog(SclImportManager.class);
	public static final String JOB_ID = "scl_sync";
	public static final ZoneId PORTAL_ZONE = ZoneId.of("America/Santiago");
	/** pause between portal requests: the portal is a live production system */
	protected static final long PAUSE_MS = 250;
	protected static final ReentrantLock LOCK = new ReentrantLock();

	protected final MediaArchive fieldArchive;
	protected SclClient fieldClient = new SclClient();
	protected SclParser fieldParser = new SclParser();

	public SclImportManager(MediaArchive inArchive)
	{
		fieldArchive = inArchive;
	}

	public void setClient(SclClient inClient)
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

	/** @return the closed fsejecucionfuente row, or null when another import already holds the lock */
	public Data runImport(String inRunType, String inAgentJobId, String inActor, Progress inProgress)
	{
		if (!LOCK.tryLock())
		{
			inProgress.log("warning", "Another SCL import is already running; skipping");
			return null;
		}
		try
		{
			return doImport(inRunType, inAgentJobId, inActor, inProgress);
		}
		finally
		{
			LOCK.unlock();
		}
	}

	/**
	 * Raw captures are the source of truth for every import and are never deleted by the importer.
	 * Layout: <webapp>/WEB-INF/data/<catalogid>/scl-raw/<yyyy-MM>/<runid>/{tablero.json, rechazado_<area>.html, verificacion_<actprog>.txt, vencimientos.html}
	 */
	protected File rawDir(Date inStarted, String inRunId)
	{
		String month = new java.text.SimpleDateFormat("yyyy-MM").format(inStarted);
		String path = "/WEB-INF/data/" + fieldArchive.getCatalogId() + "/scl-raw/" + month + "/" + inRunId;
		File dir = new File(fieldArchive.getPageManager().getRepository().getStub(path).getAbsolutePath());
		dir.mkdirs();
		return dir;
	}

	/** Writes to a temp file then renames, so a crash never leaves a half-written capture under the final name */
	protected static void writeAtomic(File inFile, byte[] inBody) throws java.io.IOException
	{
		java.nio.file.Path tmp = java.nio.file.Path.of(inFile.getPath() + ".part");
		Files.write(tmp, inBody);
		Files.move(tmp, inFile.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
	}

	protected static class Counts
	{
		long read, written, rejected, expected, expiring;
	}

	protected Data doImport(String inRunType, String inAgentJobId, String inActor, Progress inProgress)
	{
		Searcher runs = fieldArchive.getSearcher("fsejecucionfuente");

		Date started = new Date();
		MultiValued run = (MultiValued) runs.createNewData();
		run.setId("scl-" + new java.text.SimpleDateFormat("yyyyMMddHHmmss").format(started) + "-" + UUID.randomUUID().toString().substring(0, 6));
		run.setValue("fstenant", "fulservice");
		run.setValue("fssistemafuente", "scl");
		run.setValue("fstipoejecucion", inRunType);
		run.setValue("fsstartedat", started);
		run.setValue("fsestadoejecucion", "running");
		run.setValue("fsagentjob", inAgentJobId);
		run.setValue("fscorrelationid", run.getId());
		run.setValue("fstipoactor", inActor == null ? "agent" : "human");
		run.setValue("fsactorref", "sclSyncSkill");
		run.setValue("datecreated", started);
		runs.saveData(run);
		inProgress.log("info", "Started SCL " + inRunType + " import " + run.getId());

		Counts n = new Counts();
		String status = "success";
		String errorCode = null, errorDetail = null;
		File dir = null;
		try
		{
			dir = rawDir(started, run.getId());

			// 1. tablero: per-área counts; the rechazado column says which áreas to open
			byte[] body = fieldClient.contratista();
			writeAtomic(new File(dir, "tablero.json"), body);
			SclParser.Table tablero = fieldParser.parseTablero(body);
			inProgress.log("info", "Tablero: " + tablero.rows.size() + " áreas (" + body.length + " bytes)");

			// 2. rejected documents, área by área
			importRejections(tablero, dir, run.getId(), started, n, inProgress);

			// 3. documents about to expire
			pause();
			byte[] venc = fieldClient.vencimientos();
			writeAtomic(new File(dir, "vencimientos.html"), venc);
			n.expiring = importVencimientos(fieldParser.parseVencimientos(venc), run.getId(), started);
			inProgress.log("info", "Por vencer: " + n.expiring + " documents");

			saveCaptureRecord(dir, run.getId(), started, tablero.rows.size(), n);
			if (n.rejected > 0)
			{
				status = "partial";
				errorCode = "structure";
				errorDetail = n.rejected + " rejected document(s) could not be read; tablero says " + n.expected + ", read " + n.read;
			}
		}
		catch (SclException ex)
		{
			status = n.written > 0 ? "partial" : "failed";
			errorCode = ex.getCode();
			errorDetail = ex.getMessage();
			inProgress.log("error", "Import stopped: " + ex.getCode() + " - " + ex.getMessage());
		}
		catch (Exception ex)
		{
			status = n.written > 0 ? "partial" : "failed";
			errorCode = "internal";
			errorDetail = ex.getClass().getSimpleName() + ": " + ex.getMessage();
			log.error("SCL import failed", ex);
			inProgress.log("error", "Import failed: " + errorDetail);
		}

		Date finished = new Date();
		run.setValue("fsfinishedat", finished);
		run.setValue("fssourceasof", finished);
		run.setValue("fsestadoejecucion", status);
		run.setValue("fsrecordsread", n.read + n.expiring);
		run.setValue("fsrecordswritten", n.written + n.expiring);
		run.setValue("fsrecordsrejected", n.rejected);
		run.setValue("fserrorcode", errorCode);
		run.setValue("fserrordetail", errorDetail);
		runs.saveData(run);
		inProgress.log("failed".equals(status) ? "error" : "success",
				"Finished: " + status + " (" + n.written + " rejections stored of " + n.expected + " on the tablero, " + n.expiring + " por vencer)");
		return run;
	}

	protected void importRejections(SclParser.Table inTablero, File inDir, String inRunId, Date inStarted, Counts n, Progress inProgress) throws Exception
	{
		Searcher decisions = fieldArchive.getSearcher("fsdecisionportal");
		CriteriaMatcher criteria = new CriteriaMatcher();
		for (Map<String, String> area : inTablero.rows)
		{
			int count = parseInt(area.get("rechazado"));
			if (count <= 0)
			{
				continue;
			}
			n.expected += count;
			String areaId = area.get("portalAreaId");
			pause();
			byte[] html = fieldClient.detail(b64(areaId), b64(area.get("portalContractorId")), SclClient.ESTADO_RECHAZADO);
			writeAtomic(new File(inDir, "rechazado_" + safe(areaId) + ".html"), html);
			SclParser.Detail detail;
			try
			{
				detail = fieldParser.parseDetail(html);
			}
			catch (SclException ex)
			{
				n.rejected += count;
				inProgress.log("warning", "Área " + area.get("area") + ": " + ex.getMessage());
				continue;
			}
			if (detail.rows.size() != count)
			{
				inProgress.log("warning", "Área " + area.get("area") + ": tablero says " + count + " rechazado, list has " + detail.rows.size());
			}
			String areaName = detail.area != null ? detail.area : area.get("area");
			for (SclParser.DetailRow row : detail.rows)
			{
				if ("vehicle".equals(row.subjectType))
				{
					n.expected--; // vehicles are out of scope (skill: gathering-scl-data)
					continue;
				}
				n.read++;
				if (row.actProg == null)
				{
					n.rejected++;
					inProgress.log("warning", "Área " + areaName + ": a rejected row has no document id; skipped");
					continue;
				}
				SclParser.Verification v = null;
				pause();
				byte[] verif = fieldClient.verification(row.actProg);
				writeAtomic(new File(inDir, "verificacion_" + safe(row.actProg) + ".txt"), verif);
				try
				{
					v = fieldParser.parseVerification(verif);
				}
				catch (SclException ex)
				{
					inProgress.log("warning", "Document " + row.actProg + ": " + ex.getMessage() + " (stored without reason)");
				}
				saveDecision(decisions, criteria, row, v, areaName, inRunId, inStarted);
				n.written++;
			}
		}
		if (n.expected > 0)
		{
			inProgress.log("info", "Rechazados: " + n.written + " stored of " + n.expected + " on the tablero" + (criteria.created > 0 ? "; " + criteria.created + " new criteria (pendiente)" : ""));
		}
	}

	protected void saveDecision(Searcher inDecisions, CriteriaMatcher inCriteria, SclParser.DetailRow inRow, SclParser.Verification inV, String inArea, String inRunId, Date inStarted)
	{
		// one row per slot and verification: a re-run updates it; a new rejection after a re-upload gets a new row
		String id = "scl-" + inRow.actProg + "-" + (inV == null || inV.reviewedAt == null ? "x" : inV.reviewedAt.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")));
		MultiValued d = (MultiValued) inDecisions.searchById(id);
		boolean isNew = d == null;
		if (isNew)
		{
			d = (MultiValued) inDecisions.createNewData();
			d.setId(id);
			d.setValue("datecreated", inStarted);
		}
		d.setValue("fstenant", "fulservice");
		d.setValue("fsplataforma", "scl");
		d.setValue("fsexternalid", inRow.actProg);
		d.setValue("fssclarea", inArea);
		d.setValue("fssclservice", inRow.service);
		d.setValue("fsrutnormalized", inRow.rut);
		d.setValue("fssubjecttype", inRow.subjectType);
		d.setValue("fsrawsubject", inRow.subject);
		d.setValue("fsrawdocument", inRow.document);
		d.setValue("fsperiod", inRow.period);
		d.setValue("fsscheduledat", toDate(inRow.scheduledAt));
		d.setValue("fsrawstatus", "rechazado");
		d.setValue("fsestadoportal", "rejected");
		d.setValue("fsrawtext", inRow.scheduledRaw);
		if (inV != null)
		{
			d.setValue("fsuploadedby", inV.uploadedBy);
			d.setValue("fsuploadedat", toDate(inV.uploadedAt));
			d.setValue("fsexpiresat", toDate(inV.expiresAt));
			d.setValue("fsreviewer", inV.reviewer);
			d.setValue("fsobservedat", toDate(inV.reviewedAt));
			d.setValue("fsobservedapprox", inV.reviewedAt == null);
			d.setValue("fsrawcriteria", String.join("\n", inV.criteria));
			d.setValue("fscriteria", inCriteria.match(inV.criteria, inStarted));
			d.setValue("fscomment", inV.comment);
		}
		else
		{
			d.setValue("fsobservedat", inStarted);
			d.setValue("fsobservedapprox", true);
		}
		d.setValue("fscheckedat", inStarted);
		d.setValue("fsejecucionfuente", inRunId);
		d.setValue("fstipoactor", "agent");
		d.setValue("fsactorref", "sclSyncSkill");
		inDecisions.saveData(d);
	}

	protected long importVencimientos(List<SclParser.Expiring> inRows, String inRunId, Date inStarted) throws Exception
	{
		Searcher searcher = fieldArchive.getSearcher("fsvencimientoportal");
		long written = 0;
		for (SclParser.Expiring e : inRows)
		{
			String key = String.join("|", e.mandante, e.area, e.contractor, e.subject, e.document, String.valueOf(e.expiresAt));
			String id = "sclv-" + sha256(key.getBytes(StandardCharsets.UTF_8)).substring(0, 20);
			Data d = (Data) searcher.searchById(id);
			if (d == null)
			{
				d = searcher.createNewData();
				d.setId(id);
				d.setValue("datecreated", inStarted);
			}
			d.setValue("fstenant", "fulservice");
			d.setValue("fsplataforma", "scl");
			d.setValue("fsrawmandante", e.mandante);
			d.setValue("fssclarea", e.area);
			d.setValue("fsrawcontractor", e.contractor);
			d.setValue("fsrawsubject", e.subject);
			d.setValue("fsrawdocument", e.document);
			d.setValue("fsexpiresat", toDate(e.expiresAt));
			d.setValue("fscheckedat", inStarted);
			d.setValue("fsejecucionfuente", inRunId);
			searcher.saveData(d);
			written++;
		}
		return written;
	}

	/** Redacted record of the capture: counts and the folder, no row data (it holds RUTs and names) */
	protected void saveCaptureRecord(File inDir, String inRunId, Date inStarted, int inAreas, Counts n) throws Exception
	{
		Searcher raws = fieldArchive.getSearcher("fsregistrocrudo");
		JSONObject safe = new JSONObject();
		safe.put("areas", inAreas);
		safe.put("rejectedOnTablero", n.expected);
		safe.put("rejectedStored", n.written);
		safe.put("expiring", n.expiring);
		safe.put("path", inDir.getAbsolutePath());
		JSONArray files = new JSONArray();
		String[] names = inDir.list();
		if (names != null)
		{
			java.util.Arrays.sort(names);
			files.addAll(java.util.Arrays.asList(names));
		}
		safe.put("files", files);
		MultiValued raw = (MultiValued) raws.createNewData();
		raw.setValue("fstenant", "fulservice");
		raw.setValue("fssistemafuente", "scl");
		raw.setValue("fsejecucionfuente", inRunId);
		raw.setValue("fsrecordtype", "scl_capture");
		raw.setValue("fsexternalid", inRunId);
		raw.setValue("fspayloadjson", safe.toJSONString());
		raw.setValue("fsredacted", true);
		raw.setValue("fsingestedat", inStarted);
		raw.setValue("datecreated", inStarted);
		raws.saveData(raw);
	}

	/**
	 * Maps each ✖ criterion to fscriteriorechazo (scl): the criterion text contains a row's fsmatchpattern, or equals its name.
	 * An unmatched criterion becomes a new pendiente row (gathering-scl-data step 11); seeded or validated rows are never edited.
	 */
	protected class CriteriaMatcher
	{
		protected final List<Data> fieldKnown = new ArrayList<>();
		int created;

		CriteriaMatcher()
		{
			HitTracker hits = fieldArchive.query("fscriteriorechazo").exact("fsplataforma", "scl").search();
			hits.enableBulkOperations();
			for (Object o : hits)
			{
				fieldKnown.add((Data) o);
			}
		}

		List<String> match(List<String> inCriteria, Date inStarted)
		{
			List<String> ids = new ArrayList<>();
			for (String c : inCriteria)
			{
				// the portal sometimes prefixes "* " and joins two criteria with " / ": every known criterion found counts
				String label = c.replaceFirst("^\\*\\s*", "").trim();
				String text = SclParser.fold(label);
				boolean found = false;
				for (Data k : new ArrayList<>(fieldKnown))
				{
					String pattern = k.get("fsmatchpattern") == null ? null : SclParser.fold(k.get("fsmatchpattern"));
					if ((pattern != null && !pattern.isEmpty() && text.contains(pattern)) || text.equals(SclParser.fold(k.getName())))
					{
						found = true;
						if (!ids.contains(k.getId()))
						{
							ids.add(k.getId());
						}
					}
				}
				if (!found)
				{
					Data hit = createPending(label, inStarted);
					if (hit != null && !ids.contains(hit.getId()))
					{
						ids.add(hit.getId());
					}
				}
			}
			return ids;
		}

		protected Data createPending(String inText, Date inStarted) throws RuntimeException
		{
			String folded = SclParser.fold(inText);
			String slug = folded.replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
			if (slug.isEmpty())
			{
				return null;
			}
			String hash;
			try
			{
				hash = sha256(folded.getBytes(StandardCharsets.UTF_8)).substring(0, 6);
			}
			catch (Exception ex)
			{
				throw new RuntimeException(ex);
			}
			String id = "scl_" + (slug.length() > 48 ? slug.substring(0, 48) : slug) + "_" + hash;
			Searcher s = fieldArchive.getSearcher("fscriteriorechazo");
			Data d = (Data) s.searchById(id);
			if (d == null)
			{
				d = s.createNewData();
				d.setId(id);
				d.setName(inText);
				d.setValue("fstenant", "fulservice");
				d.setValue("fsplataforma", "scl");
				d.setValue("fsmatchpattern", SclParser.fold(inText));
				d.setValue("fsvalidacionregla", "pendiente");
				d.setValue("fsprovenance", "SCL VERIFICACION modal (Motivos de Rechazo), first seen by scl_sync " + new java.text.SimpleDateFormat("yyyy-MM-dd").format(inStarted));
				d.setValue("active", true);
				d.setValue("datecreated", inStarted);
				s.saveData(d);
				created++;
			}
			fieldKnown.add(d);
			return d;
		}
	}

	protected static Date toDate(LocalDate inDate)
	{
		return inDate == null ? null : Date.from(inDate.atStartOfDay(PORTAL_ZONE).toInstant());
	}

	protected static Date toDate(LocalDateTime inDate)
	{
		return inDate == null ? null : Date.from(inDate.atZone(PORTAL_ZONE).toInstant());
	}

	protected static String b64(String inId)
	{
		return inId == null ? "" : Base64.getEncoder().encodeToString(inId.getBytes(StandardCharsets.UTF_8));
	}

	protected static String safe(String inName)
	{
		return inName == null ? "x" : inName.replaceAll("[^A-Za-z0-9_-]", "_");
	}

	protected static int parseInt(String inValue)
	{
		try
		{
			return Integer.parseInt(inValue.trim());
		}
		catch (Exception ex)
		{
			return 0;
		}
	}

	protected static void pause() throws SclException
	{
		try
		{
			Thread.sleep(PAUSE_MS);
		}
		catch (InterruptedException ex)
		{
			Thread.currentThread().interrupt();
			throw new SclException("interrupted", "Import interrupted");
		}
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
