package org.entermediadb.fulservice.sources;

import java.util.Date;
import java.util.Iterator;

import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.modules.BaseMediaModule;
import org.entermediadb.asset.upload.FileUpload;
import org.entermediadb.asset.upload.FileUploadItem;
import org.entermediadb.asset.upload.UploadRequest;
import org.entermediadb.fulservice.buk.BukClient;
import org.entermediadb.fulservice.geov.GeovClient;
import org.entermediadb.fulservice.geov.GeovImportManager;
import org.entermediadb.fulservice.sources.ManualUploadManager.UploadException;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.WebPageRequest;
import org.openedit.util.DateStorageUtil;

/**
 * services/fulservice/sources/* for the Submissions dashboard: what each data source (BUK, GeoVictoria,
 * DT, PreviRed, PIEE) holds, and a manual upload for the sources without a working automatic import.
 */
public class FulserviceSourcesModule extends BaseMediaModule
{
	protected static final String[] SOURCES = { "buk", "geovictoria", "dt", "previred", "piee" };

	/**
	 * GET summary.json -> {ok, sources:[{id, autoImport, uploadAllowed, empty, records, recordsLabel,
	 * activeRecords?, lastRun, lastSuccess}]}
	 */
	public void summary(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		JSONArray arr = new JSONArray();
		for (String source : SOURCES)
		{
			arr.add(sourceJson(archive, source));
		}
		JSONObject out = new JSONObject();
		out.put("ok", true);
		out.put("sources", arr);
		inReq.putPageValue("json", out.toJSONString());
	}

	protected JSONObject sourceJson(MediaArchive inArchive, String inSource)
	{
		JSONObject o = new JSONObject();
		o.put("id", inSource);
		Data lastSuccess = lastRun(inArchive, inSource, "success");
		o.put("lastRun", runJson(lastRun(inArchive, inSource, null)));
		o.put("lastSuccess", runJson(lastSuccess));
		o.put("uploadAllowed", ManualUploadManager.accepts(inSource));
		switch (inSource)
		{
			case "buk":
				o.put("autoImport", new BukClient().isConfigured());
				long workers = inArchive.query("fstrabajador").exists("fsbukemployeeid").search().size();
				o.put("records", workers);
				o.put("activeRecords", inArchive.query("fstrabajador").exists("fsbukemployeeid").exact("fsestadotrabajador", "active").search().size());
				o.put("recordsLabel", "workers");
				o.put("empty", workers == 0);
				break;
			case "geovictoria":
				o.put("autoImport", new GeovClient(GeovImportManager.sessionFile(inArchive)).isConfigured());
				// data = attendance rows read from the sheets; a stored file that could not be read does not count
				long days = inArchive.query("fsdiaasistencia").all().search().size();
				o.put("records", days);
				o.put("recordsLabel", "workerDays");
				o.put("openAnomalies", inArchive.query("fsanomaliaasistencia").exact("fsestadoproblema", "open").search().size());
				o.put("files", inArchive.query("fsregistrocrudo").exact("fssistemafuente", inSource).search().size());
				o.put("empty", days == 0);
				break;
			default:
				o.put("autoImport", false);
				putFileCounts(inArchive, inSource, o);
		}
		return o;
	}

	/** File-based sources: one fsregistrocrudo row per stored file (automatic or uploaded) */
	protected void putFileCounts(MediaArchive inArchive, String inSource, JSONObject inOut)
	{
		long files = inArchive.query("fsregistrocrudo").exact("fssistemafuente", inSource).search().size();
		inOut.put("records", files);
		inOut.put("recordsLabel", "files");
		inOut.put("empty", files == 0);
	}

	protected Data lastRun(MediaArchive inArchive, String inSource, String inStatus)
	{
		var q = inArchive.query("fsejecucionfuente").exact("fssistemafuente", inSource);
		if (inStatus != null)
		{
			q.exact("fsestadoejecucion", inStatus);
		}
		return q.sort("fsstartedatDown").searchOne();
	}

	protected JSONObject runJson(Data inRun)
	{
		if (inRun == null)
		{
			return null;
		}
		JSONObject o = new JSONObject();
		o.put("id", inRun.getId());
		o.put("status", inRun.get("fsestadoejecucion"));
		o.put("route", inRun.get("fsrutafuente"));
		o.put("startedAt", iso(inRun.getValue("fsstartedat")));
		o.put("finishedAt", iso(inRun.getValue("fsfinishedat")));
		o.put("recordsWritten", inRun.get("fsrecordswritten"));
		o.put("errorCode", inRun.get("fserrorcode"));
		o.put("actor", inRun.get("fsactoruser"));
		return o;
	}

	protected String iso(Object inDate)
	{
		Date d = DateStorageUtil.getStorageUtil().parseFromObject(inDate);
		return d == null ? null : new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(d);
	}

	/** POST upload.json?source=geovictoria|dt|previred|piee, multipart field "file" -> {ok, run} */
	public void upload(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		MediaArchive archive = getMediaArchive(inReq);
		String contentType = inReq.getRequest() == null ? null : inReq.getRequest().getContentType();
		if (inReq.getUser() == null)
		{
			fail(inReq, out, 401, "login", "Login required");
			return;
		}
		if (contentType == null || !contentType.toLowerCase().contains("multipart/form-data"))
		{
			fail(inReq, out, 400, "bad_request", "Expected a multipart/form-data upload");
			return;
		}
		FileUpload command = (FileUpload) archive.getBean("fileUpload");
		UploadRequest properties = command.parseArguments(inReq);
		String source = inReq.getRequestParameter("source");
		if (source == null || !ManualUploadManager.accepts(source))
		{
			fail(inReq, out, 400, "bad_source", "Uploads are accepted for geovictoria, dt, previred and piee only");
			return;
		}
		FileUploadItem item = null;
		if (properties != null && properties.getUploadItems() != null)
		{
			for (Iterator it = properties.getUploadItems().iterator(); it.hasNext();)
			{
				item = (FileUploadItem) it.next();
				break; // one file per upload
			}
		}
		if (item == null || item.getFileItem() == null)
		{
			fail(inReq, out, 400, "no_file", "No file in the upload");
			return;
		}
		if (item.getFileItem().getSize() > ManualUploadManager.MAX_BYTES)
		{
			fail(inReq, out, 413, "too_large", "The file is too large");
			return;
		}
		try
		{
			Data run = new ManualUploadManager(archive).store(source, item.getFileItem().get(), item.getName(), inReq.getUserName());
			out.put("ok", true);
			out.put("run", runJson(run));
			inReq.putPageValue("json", out.toJSONString());
		}
		catch (UploadException ex)
		{
			// bad_layout / no_rows: the file is stored, reading it failed
			fail(inReq, out, "internal".equals(ex.getCode()) ? 500 : 400, ex.getCode(), ex.getMessage());
		}
	}

	// ---- data views for the Sources dashboard ----

	protected static final java.util.regex.Pattern DIGITS = java.util.regex.Pattern.compile("\\d{1,12}");
	protected static final java.util.regex.Pattern DOC_FILE = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}\\.[a-z0-9]{1,8}");
	protected static final java.util.regex.Pattern RAW_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,120}");
	protected static final java.time.ZoneId ZONE = java.time.ZoneId.of("America/Santiago");

	/**
	 * GET buk.json -> {ok, employees:[{id, name, status, activeSince, docs:[{file, ext, size, date}]}]}: only the BUK
	 * employees with at least one document stored by the BUK import (buk-docs/<employeeId>/<fileId>.<ext>).
	 */
	public void bukDocuments(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			fail(inReq, out, 401, "login", "Login required");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		java.io.File root = org.entermediadb.fulservice.buk.BukImportManager.docsRoot(archive);
		java.io.File[] dirs = root.listFiles(f -> f.isDirectory() && DIGITS.matcher(f.getName()).matches());
		java.util.List<JSONObject> employees = new java.util.ArrayList<>();
		if (dirs != null)
		{
			for (java.io.File dir : dirs)
			{
				java.io.File[] files = dir.listFiles(f -> f.isFile() && DOC_FILE.matcher(f.getName()).matches());
				if (files == null || files.length == 0)
				{
					continue;
				}
				java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
				JSONArray docs = new JSONArray();
				for (java.io.File f : files)
				{
					JSONObject d = new JSONObject();
					String n = f.getName();
					d.put("file", n);
					d.put("ext", n.substring(n.lastIndexOf('.') + 1));
					d.put("size", f.length());
					d.put("date", iso(new Date(f.lastModified()))); // BUK created_at (set by the import)
					docs.add(d);
				}
				Data worker = (Data) archive.getSearcher("fstrabajador").searchById("buk-" + dir.getName());
				JSONObject e = new JSONObject();
				e.put("id", dir.getName());
				e.put("name", worker == null ? null : worker.getName());
				e.put("status", worker == null ? null : worker.get("fsestadotrabajador"));
				e.put("activeSince", worker == null ? null : iso(worker.getValue("fsactivesince")));
				e.put("docs", docs);
				employees.add(e);
			}
		}
		employees.sort((a, b) -> String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name"))));
		JSONArray arr = new JSONArray();
		arr.addAll(employees);
		out.put("ok", true);
		out.put("employees", arr);
		inReq.putPageValue("json", out.toJSONString());
	}

	/**
	 * GET attendance.json?page=1&pagesize=50&rut= -> {ok, page, pages, total, rows:[...]}: the GeoVictoria worker-days
	 * (fsdiaasistencia), newest day first. Times are HH:mm in America/Santiago.
	 */
	public void attendance(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			fail(inReq, out, 401, "login", "Login required");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		var q = archive.query("fsdiaasistencia").all();
		String rut = org.entermediadb.fulservice.geov.GeovAttendanceParser.normalizeRut(inReq.getRequestParameter("rut"));
		if (inReq.getRequestParameter("rut") != null && !inReq.getRequestParameter("rut").isBlank())
		{
			q = archive.query("fsdiaasistencia").exact("fsrutnormalized", rut == null ? "-" : rut);
		}
		org.openedit.hittracker.HitTracker hits = q.sort("fsdateDown").search();
		hits.setHitsPerPage(clamp(inReq.getRequestParameter("pagesize"), 50, 10, 200));
		hits.setPage(clamp(inReq.getRequestParameter("page"), 1, 1, Math.max(1, hits.getTotalPages())));

		java.util.Map<String, String> names = new java.util.HashMap<>();
		java.util.Map<String, String> centers = new java.util.HashMap<>();
		JSONArray rows = new JSONArray();
		for (Object o : hits.getPageOfHits())
		{
			Data d = (Data) o;
			JSONObject r = new JSONObject();
			r.put("id", d.getId());
			r.put("date", day(d.getValue("fsdate")));
			r.put("rut", formatRut(d.get("fsrutnormalized")));
			r.put("worker", lookupName(archive, "fstrabajador", d.get("fstrabajador"), names));
			r.put("costCenter", lookupName(archive, "fscentrocosto", d.get("fscentrocosto"), centers));
			r.put("dayType", d.get("fstipodia"));
			r.put("inactivity", d.get("fstipoinactividad"));
			r.put("shift", d.get("fsshiftlabel"));
			r.put("in1", time(d.getValue("fsin1at")));
			r.put("out1", time(d.getValue("fsout1at")));
			r.put("in2", time(d.getValue("fsin2at")));
			r.put("out2", time(d.getValue("fsout2at")));
			r.put("late", d.get("fslateminutes"));
			r.put("early", d.get("fsearlyminutes"));
			r.put("worked", d.get("fshtminutes"));
			r.put("justified", d.get("fsjustified"));
			rows.add(r);
		}
		out.put("ok", true);
		out.put("page", hits.getPage());
		out.put("pages", hits.getTotalPages());
		out.put("total", hits.size());
		out.put("rows", rows);
		inReq.putPageValue("json", out.toJSONString());
	}

	/** GET files.json?source=dt|geovictoria|previred|piee -> {ok, files:[{id, name, format, size, uploadedAt, actor, status, errorCode}]} */
	public void files(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			fail(inReq, out, 401, "login", "Login required");
			return;
		}
		String source = inReq.getRequestParameter("source");
		if (ManualUploadManager.rawFolder(source) == null)
		{
			fail(inReq, out, 400, "bad_source", "Files are listed for geovictoria, dt, previred and piee only");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		org.openedit.hittracker.HitTracker hits = archive.query("fsregistrocrudo").exact("fssistemafuente", source).sort("datecreatedDown").search();
		hits.setHitsPerPage(100);
		JSONArray arr = new JSONArray();
		for (Object o : hits.getPageOfHits())
		{
			Data raw = (Data) o;
			JSONObject payload = payload(raw);
			Data run = raw.get("fsejecucionfuente") == null ? null : (Data) archive.getSearcher("fsejecucionfuente").searchById(raw.get("fsejecucionfuente"));
			JSONObject f = new JSONObject();
			f.put("id", raw.getId());
			java.io.File onDisk = resolveRaw(archive, raw);
			Object name = payload.get("originalName") != null ? payload.get("originalName") : payload.get("file") != null ? payload.get("file") : onDisk == null ? null : onDisk.getName();
			f.put("name", name);
			String file = String.valueOf(payload.get("file") != null ? payload.get("file") : onDisk == null ? "" : onDisk.getName());
			f.put("format", payload.get("format") != null ? payload.get("format") : file.contains(".") ? file.substring(file.lastIndexOf('.') + 1) : null);
			f.put("size", raw.get("fsfilesize") != null ? raw.get("fsfilesize") : payload.get("size"));
			f.put("uploadedAt", iso(raw.getValue("datecreated")));
			f.put("actor", run == null ? null : run.get("fsactoruser"));
			f.put("route", run == null ? null : run.get("fsrutafuente"));
			f.put("status", run == null ? null : run.get("fsestadoejecucion"));
			f.put("errorCode", run == null ? null : run.get("fserrorcode"));
			f.put("available", onDisk != null);
			arr.add(f);
		}
		out.put("ok", true);
		out.put("files", arr);
		inReq.putPageValue("json", out.toJSONString());
	}

	/**
	 * GET download.json?kind=buk&employee=<id>&file=<fileId.ext> or ?kind=raw&id=<fsregistrocrudo id> -> the file bytes.
	 * Paths are only ever resolved inside buk-docs or the upload source's raw folder (geov-raw, dt-raw, previred-raw, piee-raw).
	 */
	public void download(WebPageRequest inReq) throws Exception
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			fail(inReq, out, 401, "login", "Login required");
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		String kind = inReq.getRequestParameter("kind");
		java.io.File file = null;
		String name = null;
		if ("buk".equals(kind))
		{
			String emp = inReq.getRequestParameter("employee");
			String fn = inReq.getRequestParameter("file");
			if (emp != null && fn != null && DIGITS.matcher(emp).matches() && DOC_FILE.matcher(fn).matches())
			{
				java.io.File root = org.entermediadb.fulservice.buk.BukImportManager.docsRoot(archive);
				file = inside(root, new java.io.File(new java.io.File(root, emp), fn));
				name = "buk_" + emp + "_" + fn;
			}
		}
		else if ("raw".equals(kind))
		{
			String id = inReq.getRequestParameter("id");
			Data raw = id != null && RAW_ID.matcher(id).matches() ? (Data) archive.getSearcher("fsregistrocrudo").searchById(id) : null;
			if (raw != null)
			{
				file = resolveRaw(archive, raw);
				Object original = payload(raw).get("originalName");
				name = original != null ? String.valueOf(original) : file == null ? null : file.getName();
			}
		}
		if (file == null)
		{
			fail(inReq, out, 404, "not_found", "File not found");
			return;
		}
		String ext = file.getName().substring(file.getName().lastIndexOf('.') + 1).toLowerCase();
		String type = switch (ext)
		{
			case "pdf" -> "application/pdf";
			case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
			case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
			case "csv" -> "text/csv";
			default -> "application/octet-stream";
		};
		javax.servlet.http.HttpServletResponse res = inReq.getResponse();
		res.setStatus(200);
		res.setContentType(type);
		res.setContentLengthLong(file.length());
		String ascii = name.replaceAll("[^A-Za-z0-9._-]", "_");
		res.setHeader("Content-Disposition", "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20"));
		res.setHeader("Cache-Control", "no-store");
		java.nio.file.Files.copy(file.toPath(), res.getOutputStream());
		res.flushBuffer();
		inReq.setHasRedirected(true);
		inReq.setCancelActions(true);
	}

	/** The stored file of an upload/capture record, only when it sits inside its source's raw folder */
	protected java.io.File resolveRaw(MediaArchive inArchive, Data inRaw)
	{
		String folder = ManualUploadManager.rawFolder(inRaw.get("fssistemafuente"));
		if (folder == null)
		{
			return null;
		}
		java.io.File root = ManualUploadManager.rawRoot(inArchive, folder);
		Object path = payload(inRaw).get("path");
		if (path != null)
		{
			return inside(root, new java.io.File(String.valueOf(path)));
		}
		// Records saved before fspayloadjson was stored have no path: the file name ends in _<run id>.<ext>
		String run = inRaw.get("fsejecucionfuente");
		if (run == null || !run.matches("[A-Za-z0-9-]+"))
		{
			return null;
		}
		java.io.File[] months = root.listFiles(java.io.File::isDirectory);
		if (months != null)
		{
			for (java.io.File month : months)
			{
				java.io.File[] hits = month.listFiles((dir, name) -> name.contains("_" + run + ".") && !name.endsWith(".part"));
				if (hits != null && hits.length == 1)
				{
					return inside(root, hits[0]);
				}
			}
		}
		return null;
	}

	/** @return the file when it exists and is under the root (no ../ or symlink escapes), else null */
	protected static java.io.File inside(java.io.File inRoot, java.io.File inFile)
	{
		try
		{
			java.nio.file.Path root = inRoot.toPath().toRealPath();
			java.nio.file.Path f = inFile.toPath().toRealPath();
			return f.startsWith(root) && java.nio.file.Files.isRegularFile(f) ? f.toFile() : null;
		}
		catch (Exception ex)
		{
			return null;
		}
	}

	protected static JSONObject payload(Data inRaw)
	{
		try
		{
			Object o = new org.json.simple.parser.JSONParser().parse(String.valueOf(inRaw.get("fspayloadjson")));
			return o instanceof JSONObject ? (JSONObject) o : new JSONObject();
		}
		catch (Exception ex)
		{
			return new JSONObject();
		}
	}

	protected static String lookupName(MediaArchive inArchive, String inTable, String inId, java.util.Map<String, String> inCache)
	{
		if (inId == null)
		{
			return null;
		}
		return inCache.computeIfAbsent(inId, k -> {
			Data d = (Data) inArchive.getSearcher(inTable).searchById(k);
			return d == null ? null : d.getName();
		});
	}

	/** "12345678K" -> "12.345.678-K" */
	protected static String formatRut(String inRut)
	{
		if (inRut == null || inRut.length() < 2)
		{
			return inRut;
		}
		String body = inRut.substring(0, inRut.length() - 1);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < body.length(); i++)
		{
			if (i > 0 && (body.length() - i) % 3 == 0)
			{
				sb.append('.');
			}
			sb.append(body.charAt(i));
		}
		return sb + "-" + inRut.charAt(inRut.length() - 1);
	}

	protected static String day(Object inDate)
	{
		Date d = DateStorageUtil.getStorageUtil().parseFromObject(inDate);
		return d == null ? null : d.toInstant().atZone(ZONE).toLocalDate().toString();
	}

	protected static String time(Object inDate)
	{
		Date d = DateStorageUtil.getStorageUtil().parseFromObject(inDate);
		return d == null ? null : java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(d.toInstant().atZone(ZONE));
	}

	protected static int clamp(String inValue, int inDefault, int inMin, int inMax)
	{
		try
		{
			return Math.max(inMin, Math.min(inMax, Integer.parseInt(inValue)));
		}
		catch (Exception ex)
		{
			return inDefault;
		}
	}

	protected void fail(WebPageRequest inReq, JSONObject inOut, int inStatus, String inCode, String inMessage)
	{
		if (inReq.getResponse() != null)
		{
			inReq.getResponse().setStatus(inStatus);
		}
		inOut.put("ok", false);
		inOut.put("errorcode", inCode);
		inOut.put("error", inMessage);
		inReq.putPageValue("json", inOut.toJSONString());
		inReq.setCancelActions(true);
	}
}
