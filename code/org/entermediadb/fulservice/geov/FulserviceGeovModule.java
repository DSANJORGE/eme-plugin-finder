package org.entermediadb.fulservice.geov;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Calendar;
import java.util.Date;

import org.entermediadb.ai.agentjobs.AgentJobManager;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.asset.modules.BaseMediaModule;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.WebPageRequest;
import org.openedit.hittracker.HitTracker;
import org.openedit.util.DateStorageUtil;

/** Endpoints for the agent_job_monitor GeoVictoria panel: status, history and "import now". */
public class FulserviceGeovModule extends BaseMediaModule
{
	protected AgentJobManager getJobManager(WebPageRequest inReq)
	{
		return (AgentJobManager) getModuleManager().getBean(inReq.findValue("catalogid"), "agentJobManager", true);
	}

	/** Makes sure the repeating geov_sync agentjob exists (seeded from the geov_sync scenario). */
	protected Data ensureJob(WebPageRequest inReq, MediaArchive inArchive)
	{
		Data job = inArchive.query("agentjob").exact("id", GeovImportManager.JOB_ID).searchOne();
		if (job == null && inArchive.getCachedData("automationscenario", GeovImportManager.JOB_ID) != null)
		{
			job = getJobManager(inReq).importRecurringScenario(GeovImportManager.JOB_ID, inReq.getUserName());
		}
		return job;
	}

	protected Data lastRun(MediaArchive inArchive, String inStatus)
	{
		var q = inArchive.query("fsejecucionfuente").exact("fssistemafuente", "geovictoria");
		if (inStatus != null)
		{
			q.exact("fsestadoejecucion", inStatus);
		}
		return q.sort("fsstartedatDown").searchOne();
	}

	protected JSONObject toJson(Data inRun)
	{
		if (inRun == null)
		{
			return null;
		}
		JSONObject o = new JSONObject();
		o.put("id", inRun.getId());
		o.put("type", inRun.get("fstipoejecucion"));
		o.put("status", inRun.get("fsestadoejecucion"));
		o.put("startedAt", iso(inRun.getValue("fsstartedat")));
		o.put("finishedAt", iso(inRun.getValue("fsfinishedat")));
		o.put("recordsRead", inRun.get("fsrecordsread"));
		o.put("recordsWritten", inRun.get("fsrecordswritten"));
		o.put("recordsRejected", inRun.get("fsrecordsrejected"));
		o.put("errorCode", inRun.get("fserrorcode"));
		o.put("errorDetail", inRun.get("fserrordetail"));
		return o;
	}

	protected String iso(Object inDate)
	{
		Date d = DateStorageUtil.getStorageUtil().parseFromObject(inDate);
		return d == null ? null : new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").format(d);
	}

	public void status(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		Data job = ensureJob(inReq, archive);
		JSONObject out = new JSONObject();
		out.put("configured", client(archive).isConfigured());
		out.put("jobId", GeovImportManager.JOB_ID);
		out.put("jobExists", job != null);
		out.put("running", GeovImportManager.isRunning());
		Data last = lastRun(archive, null);
		out.put("lastRun", toJson(last));
		out.put("lastSuccess", toJson(lastRun(archive, "success")));
		if (job != null)
		{
			out.put("jobStatus", job.get("status"));
			out.put("repeatPeriod", job.get("repeatperiod"));
			out.put("repeatTime", job.get("repeattime"));
			out.put("nextRun", nextRun(job, last));
		}
		inReq.putPageValue("json", out.toJSONString());
	}

	/** Approximation of AgentJobManager.isRepeatDue for display: minute/hour count from last run, others from repeattime. */
	protected String nextRun(Data inJob, Data inLast)
	{
		String period = inJob.get("repeatperiod");
		if (period == null)
		{
			return null;
		}
		Calendar c = Calendar.getInstance();
		Date lastStart = inLast == null ? null : DateStorageUtil.getStorageUtil().parseFromObject(inLast.getValue("fsstartedat"));
		switch (period)
		{
			case "minute":
				c.setTime(lastStart == null ? new Date() : lastStart);
				c.add(Calendar.MINUTE, 1);
				return iso(c.getTime());
			case "hour":
				c.setTime(lastStart == null ? new Date() : lastStart);
				c.add(Calendar.HOUR_OF_DAY, 1);
				return iso(c.getTime());
			default:
				String time = inJob.get("repeattime");
				int h = 0, m = 0;
				if (time != null && time.matches("\\d{1,2}:\\d{2}"))
				{
					h = Integer.parseInt(time.split(":")[0]);
					m = Integer.parseInt(time.split(":")[1]);
				}
				c.set(Calendar.HOUR_OF_DAY, h);
				c.set(Calendar.MINUTE, m);
				c.set(Calendar.SECOND, 0);
				if (c.getTime().before(new Date()))
				{
					c.add(Calendar.DAY_OF_YEAR, "weekly".equals(period) ? 7 : "monthly".equals(period) ? 30 : 1);
				}
				return iso(c.getTime());
		}
	}

	public void runs(WebPageRequest inReq)
	{
		MediaArchive archive = getMediaArchive(inReq);
		HitTracker hits = archive.query("fsejecucionfuente").exact("fssistemafuente", "geovictoria").sort("fsstartedatDown").search();
		hits.setHitsPerPage(25);
		String page = inReq.getRequestParameter("page");
		if (page != null && page.matches("\\d+"))
		{
			hits.setPage(Integer.parseInt(page));
		}
		JSONArray arr = new JSONArray();
		for (Object o : hits.getPageOfHits())
		{
			arr.add(toJson((Data) o));
		}
		JSONObject out = new JSONObject();
		out.put("total", hits.size());
		out.put("results", arr);
		inReq.putPageValue("json", out.toJSONString());
	}

	public void importNow(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			inReq.getResponse().setStatus(401);
			out.put("ok", false);
			out.put("error", "Login required");
		}
		else if (!client(getMediaArchive(inReq)).isConfigured())
		{
			inReq.getResponse().setStatus(412);
			out.put("ok", false);
			out.put("error", "No GeoVictoria session cookie; POST one to agentjob/geov/session");
		}
		else if (GeovImportManager.isRunning())
		{
			inReq.getResponse().setStatus(409);
			out.put("ok", false);
			out.put("error", "An import is already running");
		}
		else
		{
			MediaArchive archive = getMediaArchive(inReq);
			if (ensureJob(inReq, archive) == null)
			{
				inReq.getResponse().setStatus(500);
				out.put("ok", false);
				out.put("error", "Scenario geov_sync is not installed");
			}
			else
			{
				LocalDate from, to;
				try
				{
					from = parseDay(inReq.getRequestParameter("from"));
					to = parseDay(inReq.getRequestParameter("to"));
				}
				catch (DateTimeParseException ex)
				{
					inReq.getResponse().setStatus(400);
					out.put("ok", false);
					out.put("error", "from/to must be yyyy-MM-dd");
					inReq.putPageValue("json", out.toJSONString());
					return;
				}
				if (from != null && to != null && to.isBefore(from))
				{
					inReq.getResponse().setStatus(400);
					out.put("ok", false);
					out.put("error", "to is before from");
					inReq.putPageValue("json", out.toJSONString());
					return;
				}
				GeovImportManager.setPendingRange(from, to);
				getJobManager(inReq).rerunJob(GeovImportManager.JOB_ID);
				out.put("ok", true);
				out.put("jobId", GeovImportManager.JOB_ID);
			}
		}
		inReq.putPageValue("json", out.toJSONString());
	}

	protected LocalDate parseDay(String inValue)
	{
		return inValue == null || inValue.isBlank() ? null : LocalDate.parse(inValue.trim());
	}

	protected GeovClient client(MediaArchive inArchive)
	{
		return new GeovClient(GeovImportManager.sessionFile(inArchive));
	}

	/**
	 * Stores the gvportal session cookie an operator copied after logging in to GeoVictoria in a browser
	 * (we never automate the reCAPTCHA login). POST cookie=<Cookie header value>. The value is never echoed.
	 */
	public void session(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		String cookie = inReq.getRequestParameter("cookie");
		if (inReq.getUser() == null)
		{
			inReq.getResponse().setStatus(401);
			out.put("ok", false);
			out.put("error", "Login required");
		}
		else if (cookie == null || cookie.isBlank() || cookie.contains("\n") || cookie.contains("\r"))
		{
			inReq.getResponse().setStatus(400);
			out.put("ok", false);
			out.put("error", "Missing or invalid parameter: cookie");
		}
		else
		{
			File file = GeovImportManager.sessionFile(getMediaArchive(inReq));
			try
			{
				file.getParentFile().mkdirs();
				Path tmp = Path.of(file.getPath() + ".part");
				Files.writeString(tmp, cookie.trim(), StandardCharsets.UTF_8);
				try
				{
					Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
				}
				catch (UnsupportedOperationException ex)
				{
					// non-POSIX filesystem: keep default permissions
				}
				Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				out.put("ok", true);
				out.put("updatedBy", inReq.getUserName());
			}
			catch (Exception ex)
			{
				inReq.getResponse().setStatus(500);
				out.put("ok", false);
				out.put("error", "Could not store the session: " + ex.getClass().getSimpleName());
			}
		}
		inReq.putPageValue("json", out.toJSONString());
	}
}
