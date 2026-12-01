package org.entermediadb.fulservice.geov;

import java.time.LocalDate;

import org.entermediadb.ai.AgentContext;
import org.entermediadb.ai.BaseSkill;
import org.entermediadb.ai.llm.BasicLlmResponse;
import org.entermediadb.asset.MediaArchive;
import org.entermediadb.fulservice.buk.BukSyncSkill;
import org.openedit.Data;

/** Agent skill behind the repeating "geov_sync" job: downloads the GeoVictoria attendance Excel to disk. */
public class GeovSyncSkill extends BaseSkill
{
	@Override
	public void process(AgentContext inContext)
	{
		final MediaArchive archive = getMediaArchive();
		final String jobid = inContext.getCurrentAgentJob() == null ? GeovImportManager.JOB_ID : inContext.getCurrentAgentJob().getId();
		final String stepid = inContext.getCurrentAgentJobStep() == null ? "" : inContext.getCurrentAgentJobStep().getId();

		LocalDate[] range = GeovImportManager.takePendingRange();
		GeovImportManager manager = new GeovImportManager(archive);
		Data run = manager.runImport("full", jobid, null, range == null ? null : range[0], range == null ? null : range[1],
				(type, message) -> BukSyncSkill.appendLog(archive, jobid, stepid, type, message));

		BasicLlmResponse response = new BasicLlmResponse();
		if (run == null)
		{
			response.setMessage("GeoVictoria import skipped: another import is running.");
		}
		else
		{
			response.setMessage("GeoVictoria import " + run.get("fsestadoejecucion") + "."
					+ (run.get("fserrorcode") == null ? "" : " Error: " + run.get("fserrorcode")));
		}
		inContext.setLastResponse(response);
		super.process(inContext);
	}
}
