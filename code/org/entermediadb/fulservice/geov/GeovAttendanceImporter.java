package org.entermediadb.fulservice.geov;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.entermediadb.asset.MediaArchive;
import org.entermediadb.fulservice.geov.GeovAttendanceParser.Day;
import org.entermediadb.fulservice.geov.GeovAttendanceParser.LayoutException;
import org.entermediadb.fulservice.geov.GeovAttendanceParser.Result;
import org.entermediadb.fulservice.geov.SheetReader.SheetException;
import org.json.simple.JSONObject;
import org.openedit.Data;
import org.openedit.hittracker.HitTracker;
import org.openedit.data.Searcher;

/**
 * Reads a GeoVictoria "Gestión de asistencia" file into the attendance tables
 * (.agents/skills/gathering-geovictoria/SKILL.md, steps 9-11):
 *
 * - fsdiaasistencia: one row per worker × cost center × day (upsert, deterministic id)
 * - fsanomaliaasistencia: in-file rules (doble_entrada, sin_salida, ausencia, colacion_missing) for
 *   complete days only (before today, America/Santiago); existing anomalies are never reopened
 * - fsresumenasistencia: per worker × cost center × period, recomputed from every stored day of the period
 *
 * Workers are keyed by the normalized RUT (fsrutnormalized: digits + DV, not hashed; restricted, never logged).
 * Names are never stored. fstrabajador is linked only when a worker with that RUT exists; none is created.
 * Rules that need other sources (vacaciones_mismatch, zero_punches, cross_cc) and human task routing are
 * not done here.
 */
public class GeovAttendanceImporter
{
	public static final ZoneId ZONE = ZoneId.of("America/Santiago");
	protected static final int BATCH = 500;

	public static class ImportException extends Exception
	{
		protected final String fieldCode;

		public ImportException(String inCode, String inMessage)
		{
			super(inMessage);
			fieldCode = inCode;
		}

		public String getCode()
		{
			return fieldCode;
		}
	}

	/** What one file produced; also stored on the run as fsrecordcounts */
	public static class Stats
	{
		public int rowsRead, rowsRejected, workerDays, workers, groups, matchedWorkers, unmappedGroups, anomaliesCreated, summaries;
		public LocalDate from, to;

		public JSONObject toJson()
		{
			JSONObject o = new JSONObject();
			o.put("rowsRead", rowsRead);
			o.put("rowsRejected", rowsRejected);
			o.put("workerDays", workerDays);
			o.put("workers", workers);
			o.put("groups", groups);
			o.put("matchedWorkers", matchedWorkers);
			o.put("unmappedGroups", unmappedGroups);
			o.put("anomaliesCreated", anomaliesCreated);
			o.put("summaries", summaries);
			o.put("from", from == null ? null : from.toString());
			o.put("to", to == null ? null : to.toString());
			return o;
		}
	}

	protected final MediaArchive fieldArchive;

	public GeovAttendanceImporter(MediaArchive inArchive)
	{
		fieldArchive = inArchive;
	}

	/**
	 * @param inFormat xlsx or csv
	 * @param inRunId the fsejecucionfuente this file belongs to
	 * @param inRawId the fsregistrocrudo file record
	 */
	public Stats importFile(byte[] inBody, String inFormat, String inRunId, String inRawId) throws ImportException
	{
		Result parsed;
		try
		{
			parsed = new GeovAttendanceParser().parse(SheetReader.read(inBody, inFormat));
		}
		catch (SheetException | LayoutException ex)
		{
			throw new ImportException("bad_layout", ex.getMessage());
		}
		if (parsed.days.isEmpty())
		{
			throw new ImportException("no_rows", "The file has no attendance rows");
		}

		Stats st = new Stats();
		st.rowsRead = parsed.rowsRead;
		st.rowsRejected = parsed.rowsRejected;
		Map<String, String> ccByStore = new HashMap<>(), ccByName = new HashMap<>();
		loadCostCenters(ccByStore, ccByName);
		Map<String, String> workerByRut = loadWorkers();

		Date now = new Date();
		LocalDate today = LocalDate.now(ZONE);
		Searcher daySearcher = fieldArchive.getSearcher("fsdiaasistencia");
		Searcher anomalySearcher = fieldArchive.getSearcher("fsanomaliaasistencia");
		Set<String> periods = new TreeSet<>(), ruts = new HashSet<>(), groups = new HashSet<>(), unmapped = new HashSet<>(), matched = new HashSet<>();
		List<Data> dayRows = new ArrayList<>();
		Map<String, Data> anomalies = new LinkedHashMap<>();

		for (Day d : parsed.days)
		{
			String rut = d.rut;
			String cc = d.storeNumber != null ? ccByStore.get(stripZeros(d.storeNumber)) : null;
			if (cc == null && d.grupo != null)
			{
				cc = ccByName.get(d.grupo);
			}
			if (d.grupo != null)
			{
				groups.add(d.grupo);
				if (cc == null)
				{
					unmapped.add(d.grupo);
				}
			}
			String ccKey = cc != null ? cc : "grupo:" + (d.grupo == null ? "" : d.grupo);
			String worker = workerByRut.get(rut);
			ruts.add(rut);
			if (worker != null)
			{
				matched.add(rut);
			}
			String period = d.date.toString().substring(0, 7);
			periods.add(period);
			st.from = st.from == null || d.date.isBefore(st.from) ? d.date : st.from;
			st.to = st.to == null || d.date.isAfter(st.to) ? d.date : st.to;

			Data row = daySearcher.createNewData();
			row.setId("gvd-" + shortHash(rut + "|" + ccKey + "|" + d.date));
			row.setValue("fstenant", "fulservice");
			row.setValue("fsrutnormalized", rut);
			row.setValue("fstrabajador", worker);
			row.setValue("fscentrocosto", cc);
			row.setValue("fsperiod", period);
			row.setValue("fsdate", toDate(d.date, 0));
			row.setValue("fstipodia", d.tipoDia);
			row.setValue("fstipoinactividad", d.tipoInactividad);
			row.setValue("fsshiftlabel", d.shiftLabel);
			row.setValue("fsbreakminutes", d.breakMinutes);
			Integer[] at = absoluteMinutes(d);
			row.setValue("fsin1at", toDate(d.date, at[0]));
			row.setValue("fsout1at", toDate(d.date, at[1]));
			row.setValue("fsin2at", toDate(d.date, at[2]));
			row.setValue("fsout2at", toDate(d.date, at[3]));
			row.setValue("fsmarktypes", markTypes(d));
			row.setValue("fslateminutes", d.lateMinutes);
			row.setValue("fsearlyminutes", d.earlyMinutes);
			row.setValue("fsjustified", d.justified);
			row.setValue("fsheaminutes", d.hea);
			row.setValue("fshecminutes", d.hec);
			row.setValue("fshntminutes", d.hnt);
			row.setValue("fshtminutes", d.ht);
			row.setValue("fsclasificacion", "medical_leave".equals(d.tipoInactividad) ? "sensitive_health" : "restricted");
			row.setValue("fsejecucionfuente", inRunId);
			row.setValue("fsregistrocrudo", inRawId);
			row.setValue("datecreated", now);
			row.setValue("datemodified", now);
			dayRows.add(row);

			if (d.date.isBefore(today)) // today's shifts may still be running
			{
				for (String type : anomalyTypes(d))
				{
					Data a = anomalySearcher.createNewData();
					a.setId("gva-" + shortHash(rut + "|" + ccKey + "|" + d.date + "|" + type));
					a.setValue("fstenant", "fulservice");
					a.setValue("fsrutnormalized", rut);
					a.setValue("fstrabajador", worker);
					a.setValue("fscentrocosto", cc);
					a.setValue("fsperiod", period);
					a.setValue("fsdate", toDate(d.date, 0));
					a.setValue("fstipoanomalia", type);
					a.setValue("fsestadoproblema", "open");
					a.setValue("fsseveridad", "p1");
					a.setValue("fsregistrocrudo", inRawId);
					a.setValue("fsdetail", "rule=" + type + "; marks=" + markPattern(d));
					a.setValue("datecreated", now);
					a.setValue("datemodified", now);
					anomalies.put(a.getId(), a);
				}
			}
		}

		saveBatched(daySearcher, dayRows);
		// never overwrite an anomaly a person may already be handling
		for (String period : periods)
		{
			HitTracker existing = fieldArchive.query("fsanomaliaasistencia").exact("fsperiod", period).search();
			existing.enableBulkOperations();
			for (Object o : existing)
			{
				anomalies.remove(((Data) o).getId());
			}
		}
		saveBatched(anomalySearcher, new ArrayList<>(anomalies.values()));

		st.workerDays = dayRows.size();
		st.workers = ruts.size();
		st.matchedWorkers = matched.size();
		st.groups = groups.size();
		st.unmappedGroups = unmapped.size();
		st.anomaliesCreated = anomalies.size();
		for (String period : periods)
		{
			st.summaries += summarize(period, inRunId, now);
		}
		return st;
	}

	// ---- rules ----

	/** In-file anomaly rules from the skill, on one complete day */
	protected static List<String> anomalyTypes(Day d)
	{
		List<String> out = new ArrayList<>();
		boolean i1 = d.in1 != null, o1 = d.out1 != null, i2 = d.in2 != null, o2 = d.out2 != null;
		if (i1 && i2 && !o1)
		{
			out.add("doble_entrada");
		}
		else if ((i1 && !o1 && !i2 && !o2) || (i2 && !o2))
		{
			out.add("sin_salida");
		}
		else if (d.isScheduled() && d.breakMinutes != null && d.breakMinutes > 0 && d.hasMarks() && !(o1 && i2))
		{
			out.add("colacion_missing");
		}
		if (d.isScheduled() && !d.hasMarks() && d.permiso == null && !Boolean.TRUE.equals(d.justified))
		{
			out.add("ausencia");
		}
		return out;
	}

	/** Recomputes fsresumenasistencia for a period from every stored day (several daily files add up) */
	protected int summarize(String inPeriod, String inRunId, Date inNow)
	{
		Map<String, Map<String, Object>> acc = new LinkedHashMap<>();
		HitTracker days = fieldArchive.query("fsdiaasistencia").exact("fsperiod", inPeriod).search();
		days.enableBulkOperations();
		for (Object o : days)
		{
			Data d = (Data) o;
			String rut = d.get("fsrutnormalized");
			if (rut == null)
			{
				continue;
			}
			String cc = d.get("fscentrocosto");
			Map<String, Object> s = acc.computeIfAbsent(rut + "|" + (cc == null ? "" : cc), k -> new HashMap<>());
			s.put("rut", rut);
			s.put("cc", cc);
			if (d.get("fstrabajador") != null)
			{
				s.put("worker", d.get("fstrabajador"));
			}
			boolean marked = d.getValue("fsin1at") != null || d.getValue("fsout1at") != null || d.getValue("fsin2at") != null || d.getValue("fsout2at") != null;
			boolean scheduled = "scheduled".equals(d.get("fstipodia"));
			if (marked)
			{
				add(s, "days", 1);
			}
			if (scheduled && !marked)
			{
				add(s, "absence", 1);
			}
			long brk = num(d.getValue("fsbreakminutes"));
			if (scheduled && marked && brk > 0 && !(d.getValue("fsout1at") != null && d.getValue("fsin2at") != null))
			{
				add(s, "colacion", 1);
			}
			add(s, "hea", num(d.getValue("fsheaminutes")));
			add(s, "hec", num(d.getValue("fshecminutes")));
			add(s, "hnt", num(d.getValue("fshntminutes")));
			add(s, "ht", num(d.getValue("fshtminutes")));
		}
		HitTracker anomalies = fieldArchive.query("fsanomaliaasistencia").exact("fsperiod", inPeriod).search();
		anomalies.enableBulkOperations();
		for (Object o : anomalies)
		{
			Data a = (Data) o;
			Map<String, Object> s = acc.get(a.get("fsrutnormalized") + "|" + (a.get("fscentrocosto") == null ? "" : a.get("fscentrocosto")));
			if (s != null)
			{
				add(s, "anomalies", 1);
				String state = a.get("fsestadoproblema");
				if ("open".equals(state) || "routed".equals(state))
				{
					add(s, "open", 1);
				}
			}
		}

		Searcher searcher = fieldArchive.getSearcher("fsresumenasistencia");
		List<Data> rows = new ArrayList<>();
		for (Map<String, Object> s : acc.values())
		{
			String cc = (String) s.get("cc");
			Data r = searcher.createNewData();
			r.setId("gvr-" + shortHash(s.get("rut") + "|" + (cc == null ? "" : cc) + "|" + inPeriod));
			r.setValue("fstenant", "fulservice");
			r.setValue("fsrutnormalized", s.get("rut"));
			r.setValue("fstrabajador", s.get("worker"));
			r.setValue("fscentrocosto", cc);
			r.setValue("fsperiod", inPeriod);
			r.setValue("fsdaysworked", num(s.get("days")));
			r.setValue("fsabsencedays", num(s.get("absence")));
			r.setValue("fscolacionmissingdays", num(s.get("colacion")));
			r.setValue("fsanomalycount", num(s.get("anomalies")));
			r.setValue("fsopenanomalycount", num(s.get("open")));
			r.setValue("fsheaminutes", num(s.get("hea")));
			r.setValue("fshecminutes", num(s.get("hec")));
			r.setValue("fshntminutes", num(s.get("hnt")));
			r.setValue("fshtminutes", num(s.get("ht")));
			r.setValue("fsejecucionfuente", inRunId);
			r.setValue("fssourceasof", inNow);
			r.setValue("datecreated", inNow);
			r.setValue("datemodified", inNow);
			rows.add(r);
		}
		saveBatched(searcher, rows);
		return rows.size();
	}

	// ---- helpers ----

	protected void loadCostCenters(Map<String, String> inByStore, Map<String, String> inByName)
	{
		HitTracker all = fieldArchive.query("fscentrocosto").all().search();
		all.enableBulkOperations();
		for (Object o : all)
		{
			Data c = (Data) o;
			if (c.get("fsstorenumber") != null)
			{
				inByStore.put(stripZeros(c.get("fsstorenumber")), c.getId());
			}
			if (c.get("fsgeovictorianame") != null)
			{
				inByName.put(c.get("fsgeovictorianame").trim(), c.getId());
			}
		}
	}

	protected Map<String, String> loadWorkers()
	{
		Map<String, String> out = new HashMap<>();
		HitTracker all = fieldArchive.query("fstrabajador").exists("fsrutnormalized").search();
		all.enableBulkOperations();
		for (Object o : all)
		{
			Data w = (Data) o;
			out.put(w.get("fsrutnormalized"), w.getId());
		}
		return out;
	}

	protected void saveBatched(Searcher inSearcher, List<Data> inRows)
	{
		for (int i = 0; i < inRows.size(); i += BATCH)
		{
			Collection<Data> chunk = inRows.subList(i, Math.min(i + BATCH, inRows.size()));
			inSearcher.saveAllData(chunk, null);
		}
	}

	/** Marks as minutes from the day's midnight; an out earlier than its in belongs to the next day */
	protected static Integer[] absoluteMinutes(Day d)
	{
		Integer[] m = { d.in1, d.out1, d.in2, d.out2 };
		int base = 0;
		Integer prev = null;
		for (int i = 0; i < 4; i++)
		{
			if (m[i] == null)
			{
				continue;
			}
			if (prev != null && m[i] + base < prev)
			{
				base += 1440;
			}
			m[i] = m[i] + base;
			prev = m[i];
		}
		return m;
	}

	protected static Date toDate(LocalDate inDay, Integer inMinutes)
	{
		if (inMinutes == null)
		{
			return null;
		}
		return Date.from(inDay.atStartOfDay(ZONE).plusMinutes(inMinutes).toInstant());
	}

	protected static String markTypes(Day d)
	{
		String[] keys = { "e1", "s1", "e2", "s2" };
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < 4; i++)
		{
			if (d.markTypes[i] != null)
			{
				sb.append(sb.length() == 0 ? "" : ";").append(keys[i]).append(':').append(d.markTypes[i]);
			}
		}
		return sb.length() == 0 ? null : sb.toString();
	}

	/** e.g. "e1 s1 - -": which marks exist, never the times */
	protected static String markPattern(Day d)
	{
		return (d.in1 != null ? "e1" : "-") + " " + (d.out1 != null ? "s1" : "-") + " " + (d.in2 != null ? "e2" : "-") + " " + (d.out2 != null ? "s2" : "-");
	}

	protected static String stripZeros(String inStore)
	{
		String s = inStore.trim().replaceFirst("^0+(?=\\d)", "");
		return s;
	}

	protected static void add(Map<String, Object> inMap, String inKey, long inValue)
	{
		inMap.put(inKey, num(inMap.get(inKey)) + inValue);
	}

	protected static long num(Object inValue)
	{
		if (inValue == null)
		{
			return 0;
		}
		if (inValue instanceof Number)
		{
			return ((Number) inValue).longValue();
		}
		try
		{
			return Long.parseLong(inValue.toString().trim());
		}
		catch (NumberFormatException ex)
		{
			return 0;
		}
	}


	protected static String shortHash(String inValue)
	{
		try
		{
			return hex(MessageDigest.getInstance("SHA-256").digest(inValue.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
		}
		catch (Exception ex)
		{
			throw new IllegalStateException(ex);
		}
	}

	protected static String hex(byte[] inBytes)
	{
		StringBuilder sb = new StringBuilder();
		for (byte b : inBytes)
		{
			sb.append(String.format("%02x", b));
		}
		return sb.toString();
	}
}
