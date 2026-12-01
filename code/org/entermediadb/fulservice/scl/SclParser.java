package org.entermediadb.fulservice.scl;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

/**
 * Offline parser for a raw SCL ajax response (JSON wrapping an HTML fragment, or plain HTML).
 * Rows are keyed by header text, never by column position. Never touches the network, so a saved
 * capture can be re-parsed at any time.
 */
public class SclParser
{
	public static class Table
	{
		public final List<String> headers = new ArrayList<>();
		public final List<Map<String, String>> rows = new ArrayList<>();
	}

	/** @throws SclClient.SclException code "structure" when there is no table or a required header is missing */
	public Table parse(byte[] inBody, List<String> inRequiredHeaders) throws SclClient.SclException
	{
		String text = new String(inBody, StandardCharsets.UTF_8);
		String html = extractHtml(text);
		if (html == null)
		{
			throw new SclClient.SclException("structure", "No <table> found in the SCL response");
		}
		Document doc = Jsoup.parse(html);
		Element table = null;
		for (Element t : doc.select("table"))
		{
			if (table == null || t.select("tr").size() > table.select("tr").size())
			{
				table = t;
			}
		}
		if (table == null)
		{
			throw new SclClient.SclException("structure", "No <table> found in the SCL response");
		}
		Elements headRows = table.select("thead tr");
		Element headRow = headRows.isEmpty() ? table.select("tr").first() : headRows.last();
		Table out = new Table();
		for (Element h : headRow.children())
		{
			out.headers.add(clean(h.text()));
		}
		if (out.headers.isEmpty() || out.headers.stream().allMatch(String::isEmpty))
		{
			throw new SclClient.SclException("structure", "SCL table has no readable headers");
		}
		if (inRequiredHeaders != null)
		{
			List<String> missing = new ArrayList<>();
			for (String need : inRequiredHeaders)
			{
				if (out.headers.stream().noneMatch(x -> x.equalsIgnoreCase(need)))
				{
					missing.add(need);
				}
			}
			if (!missing.isEmpty())
			{
				throw new SclClient.SclException("structure", "SCL table is missing header(s) " + missing + "; found " + out.headers);
			}
		}
		Elements bodyRows = table.select("tbody tr");
		if (bodyRows.isEmpty())
		{
			bodyRows = new Elements(table.select("tr"));
			bodyRows.remove(0);
		}
		for (Element tr : bodyRows)
		{
			Elements cells = tr.children().select("td");
			if (cells.isEmpty())
			{
				continue;
			}
			Map<String, String> row = new LinkedHashMap<>();
			for (int i = 0; i < out.headers.size() && i < cells.size(); i++)
			{
				String key = out.headers.get(i).isEmpty() ? "col" + i : out.headers.get(i);
				row.put(key, clean(cells.get(i).text()));
				Element link = cells.get(i).selectFirst("a[href]");
				if (link != null)
				{
					row.put(key + "__href", link.attr("href"));
				}
			}
			for (org.jsoup.nodes.Attribute a : tr.attributes())
			{
				if (a.getKey().startsWith("data-"))
				{
					row.put("@" + a.getKey(), a.getValue());
				}
			}
			out.rows.add(row);
		}
		return out;
	}

	/** Column order of "Tablero resumen" (page header: área/faena, sin subir, por revisar, aprobado, rechazado, anulado, estado) */
	public static final List<String> TABLERO_HEADERS = List.of("area", "sin subir", "por revisar", "aprobado", "rechazado", "anulado", "estado");
	/** Status code the portal puts in each count cell's onclick, in the same column order as TABLERO_HEADERS[1..5] */
	protected static final String[] TABLERO_CODES = { "99", "2", "4", "3", "1" };
	protected static final java.util.regex.Pattern DETAIL_CALL = java.util.regex.Pattern.compile("verDetalleResumenActividad\\('([^']*)','([^']*)',(\\d+)\\)");

	/**
	 * Parses the DataTables server-side JSON returned by contratista.ajax.php act 5004
	 * ({draw, recordsTotal, recordsFiltered, data:[[area, n, n, n, n, n, estado], ...]}).
	 * Each count cell is an HTML div whose onclick carries base64 ids (area, contractor) and the status code;
	 * those ids are kept for drilling into the detail lists later.
	 */
	public Table parseTablero(byte[] inBody) throws SclClient.SclException
	{
		Object json;
		try
		{
			json = new JSONParser().parse(new String(inBody, StandardCharsets.UTF_8));
		}
		catch (Exception ex)
		{
			throw new SclClient.SclException("structure", "SCL tablero reply is not JSON");
		}
		if (!(json instanceof JSONObject) || !(((JSONObject) json).get("data") instanceof JSONArray))
		{
			throw new SclClient.SclException("structure", "SCL tablero reply has no \"data\" array");
		}
		JSONObject root = (JSONObject) json;
		JSONArray data = (JSONArray) root.get("data");
		Object filtered = root.get("recordsFiltered");
		if (filtered instanceof Number && ((Number) filtered).intValue() != data.size())
		{
			throw new SclClient.SclException("structure", "SCL tablero is incomplete: recordsFiltered=" + filtered + " but " + data.size() + " rows returned (paging?)");
		}
		Table out = new Table();
		out.headers.addAll(TABLERO_HEADERS);
		int n = 0;
		for (Object o : data)
		{
			n++;
			JSONArray cells = o instanceof JSONArray ? (JSONArray) o : null;
			if (cells == null || cells.size() != TABLERO_HEADERS.size())
			{
				throw new SclClient.SclException("structure", "SCL tablero row " + n + " has " + (cells == null ? 0 : cells.size()) + " cells, expected " + TABLERO_HEADERS.size());
			}
			Map<String, String> row = new LinkedHashMap<>();
			row.put("area", clean(Jsoup.parse(String.valueOf(cells.get(0))).text()));
			String areaId = null, contractorId = null;
			for (int i = 1; i <= 5; i++)
			{
				String cell = String.valueOf(cells.get(i));
				row.put(TABLERO_HEADERS.get(i), clean(Jsoup.parse(cell).text()));
				java.util.regex.Matcher m = DETAIL_CALL.matcher(cell);
				if (!m.find() || !TABLERO_CODES[i - 1].equals(m.group(3)))
				{
					throw new SclClient.SclException("structure", "SCL tablero row " + n + " column '" + TABLERO_HEADERS.get(i) + "' no longer carries status code " + TABLERO_CODES[i - 1]);
				}
				areaId = decode(m.group(1));
				contractorId = decode(m.group(2));
			}
			row.put("estado", clean(Jsoup.parse(String.valueOf(cells.get(6))).text()));
			row.put("portalAreaId", areaId);
			row.put("portalContractorId", contractorId);
			out.rows.add(row);
		}
		return out;
	}

	// ---------------------------------------------------------------- rejections

	/** One row of a tablero Detalle list (Identificador · Descripcion · Servicio · Documento · Programación [Mes] · Acción) */
	public static class DetailRow
	{
		/** SCL act_prog: the portal id of this document slot (feeds the VERIFICACION call) */
		public String actProg;
		/** Identificador as shown (worker RUT, company RUT or vehicle plate) */
		public String identifier;
		/** valid RUT, normalized (body + DV, no dots); null for vehicles */
		public String rut;
		/** worker | company | vehicle */
		public String subjectType;
		public String subject;
		public String service;
		public String document;
		/** Programación cell verbatim, e.g. "2026-10-27 [octubre]" */
		public String scheduledRaw;
		public java.time.LocalDate scheduledAt;
		/** YYYY-MM of the bracketed Mes Correspondiente */
		public String period;
	}

	public static class Detail
	{
		/** Área name from the list title */
		public String area;
		/** estado label from the list title (rechazado, por revisar, ...) */
		public String status;
		public final List<DetailRow> rows = new ArrayList<>();
	}

	protected static final java.util.regex.Pattern PROGRAMACION = java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\s*\\[\\s*([^\\]]+?)\\s*\\]");
	protected static final java.util.regex.Pattern ACT_PROG = java.util.regex.Pattern.compile("(?:verUltimoDocumentoActividad|verHistorialDocumento)\\((\\d+)\\)|btn_subir_doc_(\\d+)");
	protected static final List<String> MESES = List.of("enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre");

	/** Parses the HTML of contratista.ajax.php act_index=1 (one área, one status). Columns are found by header text. */
	public Detail parseDetail(byte[] inBody) throws SclClient.SclException
	{
		Document doc = Jsoup.parse(new String(inBody, StandardCharsets.UTF_8));
		Element table = doc.selectFirst("table#actividad_detalle_tbl");
		if (table == null)
		{
			throw new SclClient.SclException("structure", "SCL detail reply has no table#actividad_detalle_tbl");
		}
		Detail out = new Detail();
		Element title = doc.selectFirst("h2");
		if (title != null)
		{
			Elements bold = title.select("b");
			out.status = bold.size() > 0 ? clean(bold.get(0).text()) : null;
			out.area = bold.size() > 1 ? clean(bold.get(1).text()) : null;
		}
		List<String> headers = new ArrayList<>();
		Element headRow = table.selectFirst("thead tr");
		if (headRow == null)
		{
			throw new SclClient.SclException("structure", "SCL detail table has no header row");
		}
		for (Element th : headRow.select("th"))
		{
			headers.add(fold(th.text()));
		}
		int cId = col(headers, "identificador"), cDesc = col(headers, "descripcion"), cServ = col(headers, "servicio"), cDoc = col(headers, "documento"), cProg = col(headers, "programacion");
		if (cId < 0 || cDesc < 0 || cDoc < 0 || cProg < 0)
		{
			throw new SclClient.SclException("structure", "SCL detail table is missing a required header; found " + headers);
		}
		for (Element tr : table.select("tbody tr"))
		{
			Elements td = tr.select("> td");
			if (td.size() < headers.size() - 1) // DataTables' "no data" row is one colspan cell
			{
				continue;
			}
			DetailRow r = new DetailRow();
			r.identifier = clean(td.get(cId).text());
			r.subject = clean(td.get(cDesc).text());
			r.service = cServ < 0 ? null : clean(td.get(cServ).text());
			r.document = clean(td.get(cDoc).text());
			r.scheduledRaw = clean(td.get(cProg).text());
			java.util.regex.Matcher pm = PROGRAMACION.matcher(r.scheduledRaw);
			if (pm.find())
			{
				r.scheduledAt = java.time.LocalDate.parse(pm.group(1));
				r.period = period(r.scheduledAt, pm.group(2));
			}
			java.util.regex.Matcher am = ACT_PROG.matcher(tr.html());
			if (am.find())
			{
				r.actProg = am.group(1) != null ? am.group(1) : am.group(2);
			}
			r.rut = org.entermediadb.fulservice.geov.GeovAttendanceParser.normalizeRut(r.identifier);
			if (r.rut == null)
			{
				r.subjectType = "vehicle";
			}
			else
			{
				long body = Long.parseLong(r.rut.substring(0, r.rut.length() - 1));
				r.subjectType = body >= 50_000_000L ? "company" : "worker"; // Chilean company RUTs start at 50.000.000
			}
			out.rows.add(r);
		}
		return out;
	}

	/**
	 * YYYY-MM of the bracketed month. The bracket has no year: the period is the latest month with that name
	 * on or before the Programación date (the due date falls in M or M+1, never before M).
	 */
	protected static String period(java.time.LocalDate inScheduled, String inMonthName)
	{
		int m = MESES.indexOf(fold(inMonthName)) + 1;
		if (m <= 0)
		{
			return null;
		}
		int year = inScheduled.getYear();
		if (m > inScheduled.getMonthValue())
		{
			year--;
		}
		return String.format("%04d-%02d", year, m);
	}

	/** The VERIFICACION modal of one slot (contratista.ajax.php act_index=3) */
	public static class Verification
	{
		/** portal-relative path of the reviewed file (needs a portal session to open) */
		public String file;
		public String uploadedBy;
		public java.time.LocalDateTime uploadedAt;
		public java.time.LocalDate expiresAt;
		/** "Verificado por": numeric reviewer id, kept raw */
		public String reviewer;
		public java.time.LocalDateTime reviewedAt;
		/** each ✖ item under MOTIVOS DE RECHAZO, verbatim */
		public final List<String> criteria = new ArrayList<>();
		public String comment;
	}

	protected static final java.time.format.DateTimeFormatter DMY = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy");
	protected static final java.time.format.DateTimeFormatter DMY_HMS = java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");

	/** Reply is "||"-separated HTML parts: [0] file, [1] carga + verificación info, [2] motivos, [3] comentarios, [4] ver original */
	public Verification parseVerification(byte[] inBody) throws SclClient.SclException
	{
		String[] parts = new String(inBody, StandardCharsets.UTF_8).split("\\|\\|", -1);
		if (parts.length < 4 || !fold(parts[1]).contains("informacion de carga"))
		{
			throw new SclClient.SclException("structure", "SCL verification reply has " + parts.length + " parts or no 'Información de Carga'");
		}
		Verification v = new Verification();
		v.file = clean(parts[0]);
		String section = "";
		for (Element e : Jsoup.parseBodyFragment(parts[1]).body().children())
		{
			if (e.tagName().equals("h5"))
			{
				section = fold(e.text());
				continue;
			}
			String text = clean(e.text());
			int colon = text.indexOf(':');
			if (colon < 0)
			{
				continue;
			}
			String label = fold(text.substring(0, colon));
			String value = clean(text.substring(colon + 1));
			boolean review = section.contains("verificacion");
			if (label.equals("subido por"))
			{
				v.uploadedBy = value;
			}
			else if (label.equals("verificado por"))
			{
				v.reviewer = value;
			}
			else if (label.equals("fecha vencimiento"))
			{
				v.expiresAt = date(value);
			}
			else if (label.equals("fecha"))
			{
				java.time.LocalDateTime at = dateTime(value);
				if (review)
				{
					v.reviewedAt = at;
				}
				else
				{
					v.uploadedAt = at;
				}
			}
		}
		for (Element d : Jsoup.parseBodyFragment(parts[2]).select("div"))
		{
			String c = clean(d.text());
			if (!c.isEmpty())
			{
				v.criteria.add(c);
			}
		}
		Element comment = Jsoup.parseBodyFragment(parts[3]).selectFirst("div");
		v.comment = comment == null ? null : clean(comment.text());
		if (v.comment != null && v.comment.isEmpty())
		{
			v.comment = null;
		}
		return v;
	}

	/** One row of "Mis Vencimientos" (comunes.php act 15) */
	public static class Expiring
	{
		public String mandante, area, contractor, subject, document;
		public java.time.LocalDate expiresAt;
	}

	public static final List<String> VENCIMIENTO_HEADERS = List.of("Mandante", "Faena", "Contratista", "Trab/Vehículo", "Documento", "Fecha Vencimiento");

	public List<Expiring> parseVencimientos(byte[] inBody) throws SclClient.SclException
	{
		Table t = parse(inBody, VENCIMIENTO_HEADERS);
		List<Expiring> out = new ArrayList<>();
		for (Map<String, String> row : t.rows)
		{
			Expiring e = new Expiring();
			e.mandante = row.get("Mandante");
			e.area = row.get("Faena");
			e.contractor = row.get("Contratista");
			e.subject = row.get("Trab/Vehículo");
			e.document = row.get("Documento");
			e.expiresAt = date(row.get("Fecha Vencimiento"));
			if (e.document == null || e.document.isEmpty())
			{
				continue; // DataTables' empty-table row
			}
			out.add(e);
		}
		return out;
	}

	protected static java.time.LocalDate date(String inText)
	{
		try
		{
			return inText == null || inText.isBlank() ? null : java.time.LocalDate.parse(inText.trim().substring(0, 10), DMY);
		}
		catch (Exception ex)
		{
			return null;
		}
	}

	protected static java.time.LocalDateTime dateTime(String inText)
	{
		try
		{
			return inText == null || inText.isBlank() ? null : java.time.LocalDateTime.parse(inText.trim(), DMY_HMS);
		}
		catch (Exception ex)
		{
			java.time.LocalDate d = date(inText);
			return d == null ? null : d.atStartOfDay();
		}
	}

	protected static int col(List<String> inHeaders, String inStart)
	{
		for (int i = 0; i < inHeaders.size(); i++)
		{
			if (inHeaders.get(i).startsWith(inStart))
			{
				return i;
			}
		}
		return -1;
	}

	/** lower case, no accents, single spaces */
	protected static String fold(String inText)
	{
		String s = java.text.Normalizer.normalize(clean(inText), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "");
		return s.toLowerCase(java.util.Locale.ROOT);
	}

	protected static String decode(String inBase64)
	{
		try
		{
			return new String(java.util.Base64.getDecoder().decode(inBase64), StandardCharsets.UTF_8);
		}
		catch (IllegalArgumentException ex)
		{
			return inBase64;
		}
	}

	/** Longest string value containing a table, or the whole body when it is not JSON */
	protected String extractHtml(String inText)
	{
		Object json;
		try
		{
			json = new JSONParser().parse(inText);
		}
		catch (Exception ex)
		{
			return inText.toLowerCase().contains("<table") ? inText : null;
		}
		return longestTableString(json, null);
	}

	protected String longestTableString(Object inNode, String inBest)
	{
		String best = inBest;
		if (inNode instanceof String)
		{
			String s = (String) inNode;
			if (s.toLowerCase().contains("<table") && (best == null || s.length() > best.length()))
			{
				best = s;
			}
		}
		else if (inNode instanceof JSONObject)
		{
			for (Object v : ((JSONObject) inNode).values())
			{
				best = longestTableString(v, best);
			}
		}
		else if (inNode instanceof JSONArray)
		{
			for (Object v : (JSONArray) inNode)
			{
				best = longestTableString(v, best);
			}
		}
		return best;
	}

	protected static String clean(String inText)
	{
		return inText == null ? "" : inText.replace(' ', ' ').replaceAll("\\s+", " ").trim();
	}
}
