package org.entermediadb.fulservice.scl;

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

/** Endpoints for the agent_job_monitor SCL panel: status, history and "import now". */
public class FulserviceSclModule extends BaseMediaModule
{
	protected AgentJobManager getJobManager(WebPageRequest inReq)
	{
		return (AgentJobManager) getModuleManager().getBean(inReq.findValue("catalogid"), "agentJobManager", true);
	}

	/** Makes sure the repeating scl_sync agentjob exists (seeded from the scl_sync scenario). */
	protected Data ensureJob(WebPageRequest inReq, MediaArchive inArchive)
	{
		Data job = inArchive.query("agentjob").exact("id", SclImportManager.JOB_ID).searchOne();
		if (job == null && inArchive.getCachedData("automationscenario", SclImportManager.JOB_ID) != null)
		{
			job = getJobManager(inReq).importRecurringScenario(SclImportManager.JOB_ID, inReq.getUserName());
		}
		return job;
	}

	protected Data lastRun(MediaArchive inArchive, String inStatus)
	{
		var q = inArchive.query("fsejecucionfuente").exact("fssistemafuente", "scl");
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
		out.put("configured", new SclClient().isConfigured());
		out.put("jobId", SclImportManager.JOB_ID);
		out.put("jobExists", job != null);
		out.put("running", SclImportManager.isRunning());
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

	/**
	 * Approximation of AgentJobManager.isRepeatDue for display: minute/hour count from last run, others
	 * from repeattime.
	 */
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
		HitTracker hits = archive.query("fsejecucionfuente").exact("fssistemafuente", "scl").sort("fsstartedatDown").search();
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

	/**
	 * GET fulservice/rejections/current.json: what SCL showed as rejected and about to expire in the latest
	 * run that read each list. The rows are exactly the ids that run recorded in its scl_capture
	 * fsregistrocrudo payload (the importer does not rewrite unchanged rows, so there is no per-row
	 * "last seen" date). -> {ok, configured, running, asOf, lastRun, rejections:[...], expiring:[...]}
	 */
	public void rejections(WebPageRequest inReq)
	{
		JSONObject out = new JSONObject();
		if (inReq.getUser() == null)
		{
			inReq.getResponse().setStatus(401);
			out.put("ok", false);
			out.put("error", "Login required");
			inReq.putPageValue("json", out.toJSONString());
			return;
		}
		MediaArchive archive = getMediaArchive(inReq);
		// newest capture that read the rejections, and newest that read the expiring list (usually the same one)
		java.util.List<String> rejectionIds = null, expiringIds = null;
		Data rejectionCapture = null;
		HitTracker captures = archive.query("fsregistrocrudo").exact("fssistemafuente", "scl").exact("fsrecordtype", "scl_capture").sort("datecreatedDown").search();
		int looked = 0;
		for (Object o : captures)
		{
			if (++looked > 30 || (rejectionIds != null && expiringIds != null))
			{
				break;
			}
			Data cap = (Data) o;
			JSONObject payload;
			try
			{
				payload = (JSONObject) new org.json.simple.parser.JSONParser().parse(cap.get("fspayloadjson"));
			}
			catch (Exception ex)
			{
				continue;
			}
			if (rejectionIds == null && payload.get("rejectionIds") instanceof JSONArray)
			{
				rejectionIds = strings((JSONArray) payload.get("rejectionIds"));
				rejectionCapture = cap;
			}
			if (expiringIds == null && Boolean.TRUE.equals(payload.get("expiringRead")) && payload.get("expiringIds") instanceof JSONArray)
			{
				expiringIds = strings((JSONArray) payload.get("expiringIds"));
			}
		}
		Data asOfRun = rejectionCapture == null || rejectionCapture.get("fsejecucionfuente") == null ? null
				: (Data) archive.getSearcher("fsejecucionfuente").searchById(rejectionCapture.get("fsejecucionfuente"));
		out.put("ok", true);
		out.put("configured", new SclClient().isConfigured());
		out.put("running", SclImportManager.isRunning());
		out.put("lastRun", toJson(lastRun(archive, null)));
		out.put("asOf", asOfRun == null ? null : iso(asOfRun.getValue("fsfinishedat")));
		JSONArray rejections = new JSONArray();
		JSONArray expiring = new JSONArray();
		if (rejectionIds != null && !rejectionIds.isEmpty()) // an empty id list must never become "no filter"
		{
			java.util.Map<String, String> criteriaNames = new java.util.HashMap<>();
			for (Object o : archive.query("fscriteriorechazo").exact("fsplataforma", "scl").search())
			{
				Data c = (Data) o;
				criteriaNames.put(c.getId(), c.getName());
			}
			HitTracker hits = archive.query("fsdecisionportal").ids(rejectionIds).sort("fsobservedatDown").search();
			hits.enableBulkOperations();
			for (Object o : hits)
			{
				Data d = (Data) o;
				JSONObject r = new JSONObject();
				r.put("id", d.getId());
				r.put("documentId", d.get("fsexternalid"));
				r.put("area", d.get("fssclarea"));
				r.put("service", d.get("fssclservice"));
				r.put("rut", d.get("fsrutnormalized"));
				r.put("subjectType", d.get("fssubjecttype"));
				r.put("subject", d.get("fsrawsubject"));
				r.put("document", d.get("fsrawdocument"));
				r.put("period", d.get("fsperiod"));
				r.put("scheduledAt", day(d.getValue("fsscheduledat")));
				r.put("uploadedBy", d.get("fsuploadedby"));
				r.put("uploadedAt", iso(d.getValue("fsuploadedat")));
				r.put("reviewedAt", iso(d.getValue("fsobservedat")));
				r.put("reviewer", d.get("fsreviewer"));
				r.put("expiresAt", day(d.getValue("fsexpiresat")));
				r.put("comment", d.get("fscomment"));
				JSONArray raw = new JSONArray();
				String rawCriteria = d.get("fsrawcriteria");
				if (rawCriteria != null && !rawCriteria.isBlank())
				{
					raw.addAll(java.util.Arrays.asList(rawCriteria.split("\\n")));
				}
				r.put("criteria", raw);
				JSONArray ids = new JSONArray();
				java.util.Collection<String> crit = ((org.openedit.MultiValued) d).getValues("fscriteria");
				if (crit != null)
				{
					for (String id : crit)
					{
						JSONObject c = new JSONObject();
						c.put("id", id);
						c.put("name", criteriaNames.getOrDefault(id, id));
						ids.add(c);
					}
				}
				r.put("criteriaIds", ids);
				rejections.add(r);
			}
		}
		if (expiringIds != null && !expiringIds.isEmpty())
		{
			HitTracker venc = archive.query("fsvencimientoportal").ids(expiringIds).sort("fsexpiresat").search();
			venc.enableBulkOperations();
			for (Object o : venc)
			{
				Data d = (Data) o;
				JSONObject r = new JSONObject();
				r.put("id", d.getId());
				r.put("mandante", d.get("fsrawmandante"));
				r.put("area", d.get("fssclarea"));
				r.put("contractor", d.get("fsrawcontractor"));
				r.put("subject", d.get("fsrawsubject"));
				r.put("document", d.get("fsrawdocument"));
				r.put("expiresAt", day(d.getValue("fsexpiresat")));
				expiring.add(r);
			}
		}
		out.put("rejections", rejections);
		out.put("expiring", expiring);
		inReq.putPageValue("json", out.toJSONString());
	}

	protected static java.util.List<String> strings(JSONArray inArray)
	{
		java.util.List<String> out = new java.util.ArrayList<>();
		for (Object o : inArray)
		{
			out.add(String.valueOf(o));
		}
		return out;
	}

	/** yyyy-MM-dd in the portal's time zone */
	protected String day(Object inDate)
	{
		Date d = DateStorageUtil.getStorageUtil().parseFromObject(inDate);
		if (d == null)
		{
			return null;
		}
		return d.toInstant().atZone(SclImportManager.PORTAL_ZONE).toLocalDate().toString();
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
		else if (!new SclClient().isConfigured())
		{
			inReq.getResponse().setStatus(412);
			out.put("ok", false);
			out.put("error", "SCL credentials are not configured on the server");
		}
		else if (SclImportManager.isRunning())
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
				out.put("error", "Scenario scl_sync is not installed");
			}
			else
			{
				getJobManager(inReq).rerunJob(SclImportManager.JOB_ID);
				out.put("ok", true);
				out.put("jobId", SclImportManager.JOB_ID);
			}
		}
		inReq.putPageValue("json", out.toJSONString());
	}
}
