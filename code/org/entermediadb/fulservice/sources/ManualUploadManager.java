package org.entermediadb.fulservice.sources;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

import org.entermediadb.asset.MediaArchive;
import org.entermediadb.fulservice.geov.GeovAttendanceImporter;
import org.entermediadb.fulservice.geov.GeovAttendanceImporter.ImportException;
import org.entermediadb.fulservice.geov.GeovAttendanceImporter.Stats;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.MultiValued;
import org.openedit.data.Searcher;

/**
 * Stores a file a person uploaded for a source whose automatic import is not available (GeoVictoria
 * attendance Excel, DT certificates, PreviRed certificates, PIEE licencias). Same storage contract as the automatic importers: the raw file is
 * kept on disk under WEB-INF/data/<catalog>/<source>-raw/<yyyy-MM>/, one fsejecucionfuente row
 * (fsrutafuente=human_upload, fstipoejecucion=manual_intake) and one redacted fsregistrocrudo row.
 * GeoVictoria attendance files (.xlsx or .csv) are then read into the attendance tables by
 * GeovAttendanceImporter; other sources are stored only.
 */
public class ManualUploadManager
{
	public static final long MAX_BYTES = 25L * 1024 * 1024;

	protected final MediaArchive fieldArchive;

	public ManualUploadManager(MediaArchive inArchive)
	{
		fieldArchive = inArchive;
	}

	public static class UploadException extends Exception
	{
		protected final String fieldCode;

		public UploadException(String inCode, String inMessage)
		{
			super(inMessage);
			fieldCode = inCode;
		}

		public String getCode()
		{
			return fieldCode;
		}
	}

	/** Source id (fssistemafuente) -> raw folder prefix, record type and accepted kinds */
	protected static class Spec
	{
		final String folder, prefix, recordType;
		/** true: spreadsheets only (.xlsx, .csv); false: also PDF */
		final boolean sheetsOnly;

		Spec(String inFolder, String inPrefix, String inRecordType, boolean inSheetsOnly)
		{
			folder = inFolder;
			prefix = inPrefix;
			recordType = inRecordType;
			sheetsOnly = inSheetsOnly;
		}
	}

	public static boolean accepts(String inSource)
	{
		return spec(inSource) != null;
	}

	protected static Spec spec(String inSource)
	{
		if ("geovictoria".equals(inSource))
		{
			return new Spec("geov-raw", "geov_asistencia_upload", "punch_export", true);
		}
		if ("dt".equals(inSource))
		{
			return new Spec("dt-raw", "dt_upload", "dt_document", false);
		}
		if ("previred".equals(inSource))
		{
			// contribution certificates / planillas downloaded by a person (route human_download until D-10)
			return new Spec("previred-raw", "previred_upload", "previred_document", false);
		}
		if ("piee".equals(inSource))
		{
			// licencias médicas documents from the employer portal (tramitacion.lmempleador.gob.cl)
			return new Spec("piee-raw", "piee_upload", "piee_document", false);
		}
		return null;
	}

	/** @return the file extension the content really has (xlsx, pdf, csv), or null when it is none of them */
	protected static String sniff(byte[] inBody, String inName)
	{
		if (inBody.length > 4 && inBody[0] == 'P' && inBody[1] == 'K' && inBody[2] == 3 && inBody[3] == 4)
		{
			return "xlsx";
		}
		if (inBody.length > 4 && inBody[0] == '%' && inBody[1] == 'P' && inBody[2] == 'D' && inBody[3] == 'F')
		{
			return "pdf";
		}
		String lower = inName == null ? "" : inName.toLowerCase(Locale.ROOT);
		if (lower.endsWith(".csv"))
		{
			for (int i = 0; i < Math.min(inBody.length, 4096); i++)
			{
				if (inBody[i] == 0)
				{
					return null; // binary, not a csv
				}
			}
			return "csv";
		}
		return null;
	}

	/** @return the closed fsejecucionfuente row (status success) */
	public Data store(String inSource, byte[] inBody, String inOriginalName, String inUser) throws UploadException
	{
		Spec spec = spec(inSource);
		if (spec == null)
		{
			throw new UploadException("bad_source", "Uploads are not accepted for source " + inSource);
		}
		if (inBody == null || inBody.length == 0)
		{
			throw new UploadException("empty", "The file is empty");
		}
		if (inBody.length > MAX_BYTES)
		{
			throw new UploadException("too_large", "The file is larger than " + MAX_BYTES / (1024 * 1024) + " MB");
		}
		String ext = sniff(inBody, inOriginalName);
		if (ext == null || (spec.sheetsOnly && "pdf".equals(ext)))
		{
			throw new UploadException("bad_format", spec.sheetsOnly ? "Expected an .xlsx or .csv file" : "Expected a PDF, .xlsx or .csv file");
		}

		Searcher runs = fieldArchive.getSearcher("fsejecucionfuente");
		Searcher raws = fieldArchive.getSearcher("fsregistrocrudo");
		Date now = new Date();
		String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(now);

		MultiValued run = (MultiValued) runs.createNewData();
		run.setId(inSource + "-upload-" + new SimpleDateFormat("yyyyMMddHHmmss").format(now) + "-" + UUID.randomUUID().toString().substring(0, 6));
		run.setValue("fstenant", "fulservice");
		run.setValue("fssistemafuente", inSource);
		run.setValue("fsrutafuente", "human_upload");
		run.setValue("fstipoejecucion", "manual_intake");
		run.setValue("fsstartedat", now);
		run.setValue("fscorrelationid", run.getId());
		run.setValue("fstipoactor", "human");
		run.setValue("fsactoruser", inUser);
		run.setValue("fsactorref", "manualUpload");
		run.setValue("datecreated", now);

		try
		{
			File dir = new File(rawRoot(spec.folder), new SimpleDateFormat("yyyy-MM").format(now));
			dir.mkdirs();
			File file = new File(dir, spec.prefix + "_" + stamp + "_" + run.getId() + "." + ext);
			java.nio.file.Path tmp = java.nio.file.Path.of(file.getPath() + ".part");
			Files.write(tmp, inBody);
			Files.move(tmp, file.toPath(), StandardCopyOption.ATOMIC_MOVE);
			String hash = sha256(inBody);

			JSONObject safe = new JSONObject();
			safe.put("file", file.getName());
			safe.put("path", file.getAbsolutePath());
			safe.put("originalName", safeName(inOriginalName));
			safe.put("format", ext);
			MultiValued raw = (MultiValued) raws.createNewData();
			raw.setId(run.getId() + "-file");
			raw.setValue("fstenant", "fulservice");
			raw.setValue("fssistemafuente", inSource);
			raw.setValue("fsejecucionfuente", run.getId());
			raw.setValue("fsrecordtype", spec.recordType);
			raw.setValue("fsexternalid", "upload:" + hash);
			raw.setValue("fspayloadjson", safe.toJSONString());
			raw.setValue("filehash", hash);
			raw.setValue("fsfilesize", inBody.length);
			raw.setValue("fsclasificacion", "restricted");
			raw.setValue("fsredacted", true);
			raw.setValue("fsingestedat", now);
			raw.setValue("datecreated", now);
			raws.saveData(raw);

			if ("geovictoria".equals(inSource))
			{
				// the file is already safe on disk; a read failure marks the run failed but keeps the file
				Stats st = new GeovAttendanceImporter(fieldArchive).importFile(inBody, ext, run.getId(), raw.getId());
				run.setValue("fsperiod", st.from == null ? null : st.from.toString().substring(0, 7));
				run.setValue("fsrecordcounts", st.toJson().toJSONString());
				run.setValue("fsrecordsread", st.rowsRead);
				run.setValue("fsrecordswritten", st.workerDays);
				run.setValue("fsrecordsrejected", st.rowsRejected);
			}
			else
			{
				run.setValue("fsrecordsread", 0);
				run.setValue("fsrecordswritten", 1);
				run.setValue("fsrecordsrejected", 0);
			}
			run.setValue("fsestadoejecucion", "success");
		}
		catch (ImportException ex)
		{
			run.setValue("fsestadoejecucion", "failed");
			run.setValue("fserrorcode", ex.getCode());
			run.setValue("fserrordetail", ex.getMessage());
			throw new UploadException(ex.getCode(), ex.getMessage());
		}
		catch (Exception ex)
		{
			run.setValue("fsestadoejecucion", "failed");
			run.setValue("fserrorcode", "internal");
			run.setValue("fserrordetail", ex.getClass().getSimpleName());
			throw new UploadException("internal", "Could not store the file: " + ex.getClass().getSimpleName());
		}
		finally
		{
			Date finished = new Date();
			run.setValue("fsfinishedat", finished);
			run.setValue("fssourceasof", finished);
			runs.saveData(run);
		}
		return run;
	}

	protected File rawRoot(String inFolder)
	{
		return rawRoot(fieldArchive, inFolder);
	}

	/** <webapp>/WEB-INF/data/<catalog>/<folder> */
	public static File rawRoot(MediaArchive inArchive, String inFolder)
	{
		String path = "/WEB-INF/data/" + inArchive.getCatalogId() + "/" + inFolder;
		return new File(inArchive.getPageManager().getRepository().getStub(path).getAbsolutePath());
	}

	/** Folder that holds this source's raw files (uploads and, for geovictoria, automatic captures); null for unknown sources */
	public static String rawFolder(String inSource)
	{
		Spec s = spec(inSource);
		return s == null ? null : s.folder;
	}

	/** Keeps only the base name, without path segments or control characters */
	protected static String safeName(String inName)
	{
		if (inName == null)
		{
			return null;
		}
		String base = inName.replace('\\', '/');
		base = base.substring(base.lastIndexOf('/') + 1);
		return base.replaceAll("[\\p{Cntrl}]", "");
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
