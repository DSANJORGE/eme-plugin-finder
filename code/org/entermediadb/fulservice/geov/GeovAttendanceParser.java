package org.entermediadb.fulservice.geov;

import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the GeoVictoria "Gestión de asistencia" export (see .agents/skills/gathering-geovictoria/SKILL.md,
 * field mapping) into one {@link Day} per row (worker × day).
 *
 * Columns are found by header text, by position for the repeated ones: Entró/Salió ×2, each followed by
 * its Tipo, Atraso/Adelanto and Justificado. Apellidos, Nombre and Cargo are never read. The RUT is
 * normalized (digits + DV) and is the worker key.
 *
 * Times come as "HH:MM" text (csv) or as Excel fractions of a day (xlsx); both become minutes.
 */
public class GeovAttendanceParser
{
	public static class LayoutException extends Exception
	{
		public LayoutException(String inMessage)
		{
			super(inMessage);
		}
	}

	/** One worker × day. Times are minutes from local midnight of {@link #date}. */
	public static class Day
	{
		public String rut; // normalized digits + DV (fsrutnormalized); never logged
		public String grupo;
		public String storeNumber; // "(005) ..." -> "005", null for groups without a store number
		public LocalDate date;
		public String permiso; // verbatim, null for "Ninguno"
		public String tipoDia; // scheduled, rest, unplanned, permission (fstipodia)
		public String tipoInactividad; // medical_leave, vacation, other (fstipoinactividad)
		public String shiftLabel;
		public Long breakMinutes;
		public Integer in1, out1, in2, out2;
		public String[] markTypes = new String[4];
		public long lateMinutes, earlyMinutes;
		public Boolean justified;
		public Long hea, hec, hnt, ht;

		public boolean hasMarks()
		{
			return in1 != null || out1 != null || in2 != null || out2 != null;
		}

		public boolean isScheduled()
		{
			return "scheduled".equals(tipoDia);
		}
	}

	public static class Result
	{
		public final List<Day> days = new ArrayList<>();
		public int rowsRead;
		/** rows without a valid Identificador (blank lines, totals, bad RUT) */
		public int rowsRejected;
		public List<String> headers = new ArrayList<>();
	}

	protected static final Pattern SHIFT = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*-\\s*(\\d{1,2}):(\\d{2})\\s*\\(\\s*(\\d+)\\s*mins?\\s*\\)");
	protected static final Pattern DATE = Pattern.compile("(\\d{1,2})-(\\d{1,2})-(\\d{4})");
	protected static final Pattern STORE = Pattern.compile("^\\s*\\((\\d+)\\)");
	protected static final Pattern HHMM = Pattern.compile("(-?)(\\d{1,4}):(\\d{2})(?::(\\d{2}))?");

	// column positions
	protected int cRut = -1, cGrupo = -1, cFecha = -1, cPermiso = -1, cTurno = -1, cHea = -1, cHec = -1, cHnt = -1, cHt = -1;
	protected final int[] cMark = { -1, -1, -1, -1 }; // in1, out1, in2, out2
	protected final int[] cType = { -1, -1, -1, -1 };
	protected final int[] cDelta = { -1, -1, -1, -1 }; // Atraso / Adelanto
	protected final int[] cJust = { -1, -1, -1, -1 };

	public Result parse(List<List<String>> inRows) throws LayoutException
	{
		int headerRow = findHeader(inRows);
		Result out = new Result();
		for (String h : inRows.get(headerRow))
		{
			out.headers.add(h == null ? "" : h);
		}
		mapColumns(inRows.get(headerRow));
		for (int i = headerRow + 1; i < inRows.size(); i++)
		{
			List<String> row = inRows.get(i);
			if (row.stream().allMatch(c -> c == null || c.isBlank()))
			{
				continue;
			}
			out.rowsRead++;
			Day d = toDay(row);
			if (d == null)
			{
				out.rowsRejected++;
			}
			else
			{
				out.days.add(d);
			}
		}
		return out;
	}

	protected int findHeader(List<List<String>> inRows) throws LayoutException
	{
		for (int i = 0; i < Math.min(inRows.size(), 20); i++)
		{
			boolean id = false, fecha = false;
			for (String c : inRows.get(i))
			{
				String n = norm(c);
				id |= "identificador".equals(n);
				fecha |= "fecha".equals(n);
			}
			if (id && fecha)
			{
				return i;
			}
		}
		throw new LayoutException("No header row with Identificador and Fecha (is this the Gestión de asistencia export?)");
	}

	protected void mapColumns(List<String> inHeader) throws LayoutException
	{
		int slot = -1, nextIn = 0, nextOut = 1;
		for (int i = 0; i < inHeader.size(); i++)
		{
			String h = norm(inHeader.get(i));
			switch (h)
			{
				case "identificador": cRut = i; break;
				case "grupo": cGrupo = i; break;
				case "fecha": cFecha = i; break;
				case "permiso": cPermiso = i; break;
				case "turno": cTurno = i; break;
				case "hea": cHea = i; break;
				case "hec": cHec = i; break;
				case "hnt": cHnt = i; break;
				case "ht": cHt = i; break;
				case "entro":
					slot = nextIn <= 2 ? nextIn : -1;
					nextIn += 2;
					if (slot >= 0) cMark[slot] = i;
					break;
				case "salio":
					slot = nextOut <= 3 ? nextOut : -1;
					nextOut += 2;
					if (slot >= 0) cMark[slot] = i;
					break;
				case "tipo":
					if (slot >= 0 && cType[slot] < 0) cType[slot] = i;
					break;
				case "atraso":
				case "adelanto":
					if (slot >= 0 && cDelta[slot] < 0) cDelta[slot] = i;
					break;
				case "justificado":
					if (slot >= 0 && cJust[slot] < 0) cJust[slot] = i;
					break;
				default:
					slot = h.isEmpty() ? slot : -1; // any other column ends the current mark group
			}
		}
		if (cRut < 0 || cFecha < 0 || cMark[0] < 0)
		{
			throw new LayoutException("Missing required columns (Identificador, Fecha, Entró)");
		}
	}

	protected Day toDay(List<String> inRow)
	{
		String rut = normalizeRut(cell(inRow, cRut));
		LocalDate date = parseDate(cell(inRow, cFecha));
		if (rut == null || date == null)
		{
			return null;
		}
		Day d = new Day();
		d.rut = rut;
		d.date = date;
		d.grupo = trim(cell(inRow, cGrupo));
		if (d.grupo != null)
		{
			Matcher m = STORE.matcher(d.grupo);
			d.storeNumber = m.find() ? m.group(1) : null;
		}

		String turno = trim(cell(inRow, cTurno));
		d.shiftLabel = turno;
		String nt = norm(turno);
		Matcher sm = turno == null ? null : SHIFT.matcher(turno);
		if (sm != null && sm.find())
		{
			d.tipoDia = "scheduled";
			d.breakMinutes = Long.parseLong(sm.group(5));
		}
		else if ("descanso".equals(nt))
		{
			d.tipoDia = "rest";
		}
		else if ("no planificado".equals(nt))
		{
			d.tipoDia = "unplanned";
		}

		String permiso = trim(cell(inRow, cPermiso));
		String np = norm(permiso);
		if (permiso != null && !"ninguno".equals(np))
		{
			d.permiso = permiso;
			d.tipoDia = "permission";
			d.tipoInactividad = np.startsWith("licencia medica") ? "medical_leave" : "vacaciones".equals(np) ? "vacation" : "other";
		}

		d.in1 = minutes(cell(inRow, cMark[0]));
		d.out1 = minutes(cell(inRow, cMark[1]));
		d.in2 = minutes(cell(inRow, cMark[2]));
		d.out2 = minutes(cell(inRow, cMark[3]));
		boolean anyEvent = false, allJustified = true;
		for (int s = 0; s < 4; s++)
		{
			d.markTypes[s] = trim(cell(inRow, cType[s]));
			Integer delta = minutes(cell(inRow, cDelta[s]));
			if (delta != null && delta > 0)
			{
				if (s % 2 == 0)
				{
					d.lateMinutes += delta;
				}
				else
				{
					d.earlyMinutes += delta;
				}
				anyEvent = true;
				allJustified &= Boolean.TRUE.equals(yesNo(cell(inRow, cJust[s])));
			}
		}
		d.justified = anyEvent ? allJustified : null;
		d.hea = asLong(minutes(cell(inRow, cHea)));
		d.hec = asLong(minutes(cell(inRow, cHec)));
		d.hnt = asLong(minutes(cell(inRow, cHnt)));
		d.ht = asLong(minutes(cell(inRow, cHt)));
		return d;
	}

	// ---- value helpers ----

	protected static String cell(List<String> inRow, int inCol)
	{
		return inCol < 0 || inCol >= inRow.size() ? null : inRow.get(inCol);
	}

	protected static String trim(String inValue)
	{
		if (inValue == null)
		{
			return null;
		}
		String t = inValue.trim();
		return t.isEmpty() ? null : t;
	}

	/** lowercase, no accents, trimmed: "Entró" -> "entro" */
	protected static String norm(String inValue)
	{
		if (inValue == null)
		{
			return "";
		}
		return Normalizer.normalize(inValue, Normalizer.Form.NFD).replaceAll("\\p{M}", "").trim().toLowerCase(Locale.ROOT);
	}

	protected static Long asLong(Integer inValue)
	{
		return inValue == null ? null : inValue.longValue();
	}

	/** "06:20" / "03:16:30" / Excel day fraction "0.2638..." -> minutes; blank -> null */
	public static Integer minutes(String inValue)
	{
		String v = trim(inValue);
		if (v == null)
		{
			return null;
		}
		Matcher m = HHMM.matcher(v);
		if (m.matches())
		{
			int mins = Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3)) + (m.group(4) != null && Integer.parseInt(m.group(4)) >= 30 ? 1 : 0);
			return m.group(1).isEmpty() ? mins : -mins;
		}
		try
		{
			return (int) Math.round(Double.parseDouble(v) * 1440);
		}
		catch (NumberFormatException ex)
		{
			return null;
		}
	}

	/** "Mié 01-07-2026" (weekday dropped) or an Excel date serial */
	public static LocalDate parseDate(String inValue)
	{
		String v = trim(inValue);
		if (v == null)
		{
			return null;
		}
		Matcher m = DATE.matcher(v);
		try
		{
			if (m.find())
			{
				return LocalDate.of(Integer.parseInt(m.group(3)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1)));
			}
			double serial = Double.parseDouble(v);
			if (serial > 20000 && serial < 80000)
			{
				return LocalDate.of(1899, 12, 30).plusDays((long) Math.floor(serial));
			}
		}
		catch (Exception ex)
		{
			// not a date
		}
		return null;
	}

	/** "12.345.678-k" -> "12345678K"; null when the check digit is wrong */
	public static String normalizeRut(String inValue)
	{
		if (inValue == null)
		{
			return null;
		}
		String s = inValue.replaceAll("[^0-9kK]", "").toUpperCase(Locale.ROOT);
		if (s.length() < 2 || !s.substring(0, s.length() - 1).matches("\\d+"))
		{
			return null;
		}
		String body = s.substring(0, s.length() - 1).replaceFirst("^0+(?=\\d)", "");
		char dv = s.charAt(s.length() - 1);
		int sum = 0, mul = 2;
		for (int i = body.length() - 1; i >= 0; i--)
		{
			sum += (body.charAt(i) - '0') * mul;
			mul = mul == 7 ? 2 : mul + 1;
		}
		int r = 11 - (sum % 11);
		char expected = r == 11 ? '0' : r == 10 ? 'K' : (char) ('0' + r);
		return expected == dv ? body + dv : null;
	}

	protected static Boolean yesNo(String inValue)
	{
		String n = norm(inValue);
		if (n.isEmpty())
		{
			return null;
		}
		if (n.equals("si") || n.equals("true") || n.equals("1") || n.equals("x") || n.equals("justificado"))
		{
			return true;
		}
		return false;
	}
}
