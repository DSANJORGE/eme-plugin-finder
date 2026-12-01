package org.entermediadb.fulservice.geov;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Minimal reader for the first sheet of an .xlsx (OOXML) file, or a .csv, into rows of cell text.
 * The server has POI core only (no poi-ooxml), so the xlsx is read directly: it is a zip of XML parts.
 *
 * Cells come back as their stored text: shared/inline strings as text, numbers as the raw number
 * (Excel times are fractions of a day; callers convert). Missing cells are null.
 */
public class SheetReader
{
	/** Guards against zip bombs: no single part may expand beyond this */
	protected static final long MAX_PART_BYTES = 200L * 1024 * 1024;

	public static class SheetException extends Exception
	{
		public SheetException(String inMessage)
		{
			super(inMessage);
		}
	}

	public static List<List<String>> read(byte[] inBody, String inFormat) throws SheetException
	{
		return "csv".equals(inFormat) ? readCsv(inBody) : readXlsx(inBody);
	}

	// ---- xlsx ----

	public static List<List<String>> readXlsx(byte[] inBody) throws SheetException
	{
		Map<String, byte[]> parts = new HashMap<>();
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(inBody)))
		{
			ZipEntry e;
			while ((e = zip.getNextEntry()) != null)
			{
				String name = e.getName();
				if (name.equals("xl/workbook.xml") || name.equals("xl/_rels/workbook.xml.rels") || name.equals("xl/sharedStrings.xml") || name.startsWith("xl/worksheets/sheet"))
				{
					parts.put(name, readLimited(zip));
				}
			}
		}
		catch (IOException ex)
		{
			throw new SheetException("Not a readable .xlsx file");
		}
		try
		{
			List<String> shared = parts.containsKey("xl/sharedStrings.xml") ? sharedStrings(parts.get("xl/sharedStrings.xml")) : List.of();
			String sheet = firstSheetPath(parts);
			if (sheet == null || !parts.containsKey(sheet))
			{
				throw new SheetException("The .xlsx file has no worksheet");
			}
			return sheetRows(parts.get(sheet), shared);
		}
		catch (XMLStreamException ex)
		{
			throw new SheetException("The .xlsx file is damaged");
		}
	}

	protected static byte[] readLimited(InputStream inIn) throws IOException
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[65536];
		long total = 0;
		int n;
		while ((n = inIn.read(buf)) > 0)
		{
			total += n;
			if (total > MAX_PART_BYTES)
			{
				throw new IOException("part too large");
			}
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	protected static XMLStreamReader xml(byte[] inBytes) throws XMLStreamException
	{
		XMLInputFactory f = XMLInputFactory.newFactory();
		f.setProperty(XMLInputFactory.SUPPORT_DTD, false); // no external entities
		f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
		return f.createXMLStreamReader(new ByteArrayInputStream(inBytes));
	}

	/** First sheet listed in workbook.xml, resolved through its relationship; falls back to sheet1.xml */
	protected static String firstSheetPath(Map<String, byte[]> inParts) throws XMLStreamException
	{
		String rid = null;
		if (inParts.containsKey("xl/workbook.xml"))
		{
			XMLStreamReader r = xml(inParts.get("xl/workbook.xml"));
			while (r.hasNext() && rid == null)
			{
				if (r.next() == XMLStreamConstants.START_ELEMENT && "sheet".equals(r.getLocalName()))
				{
					for (int i = 0; i < r.getAttributeCount(); i++)
					{
						if ("id".equals(r.getAttributeLocalName(i)))
						{
							rid = r.getAttributeValue(i);
						}
					}
				}
			}
		}
		if (rid != null && inParts.containsKey("xl/_rels/workbook.xml.rels"))
		{
			XMLStreamReader r = xml(inParts.get("xl/_rels/workbook.xml.rels"));
			while (r.hasNext())
			{
				if (r.next() == XMLStreamConstants.START_ELEMENT && "Relationship".equals(r.getLocalName()) && rid.equals(r.getAttributeValue(null, "Id")))
				{
					String target = r.getAttributeValue(null, "Target");
					if (target != null)
					{
						return target.startsWith("/") ? target.substring(1) : "xl/" + target;
					}
				}
			}
		}
		return "xl/worksheets/sheet1.xml";
	}

	protected static List<String> sharedStrings(byte[] inXml) throws XMLStreamException
	{
		List<String> out = new ArrayList<>();
		XMLStreamReader r = xml(inXml);
		StringBuilder cur = null;
		boolean inPhonetic = false;
		while (r.hasNext())
		{
			int ev = r.next();
			if (ev == XMLStreamConstants.START_ELEMENT)
			{
				switch (r.getLocalName())
				{
					case "si":
						cur = new StringBuilder();
						break;
					case "rPh":
						inPhonetic = true; // phonetic hints are not part of the text
						break;
					case "t":
						if (cur != null && !inPhonetic)
						{
							cur.append(r.getElementText());
						}
						break;
					default:
				}
			}
			else if (ev == XMLStreamConstants.END_ELEMENT)
			{
				if ("si".equals(r.getLocalName()) && cur != null)
				{
					out.add(cur.toString());
					cur = null;
				}
				else if ("rPh".equals(r.getLocalName()))
				{
					inPhonetic = false;
				}
			}
		}
		return out;
	}

	protected static List<List<String>> sheetRows(byte[] inXml, List<String> inShared) throws XMLStreamException, SheetException
	{
		List<List<String>> rows = new ArrayList<>();
		XMLStreamReader r = xml(inXml);
		List<String> row = null;
		int col = -1;
		String type = null;
		StringBuilder value = null;
		while (r.hasNext())
		{
			int ev = r.next();
			if (ev == XMLStreamConstants.START_ELEMENT)
			{
				switch (r.getLocalName())
				{
					case "row":
						row = new ArrayList<>();
						String rn = r.getAttributeValue(null, "r");
						if (rn != null && rn.matches("\\d+"))
						{
							while (rows.size() < Integer.parseInt(rn) - 1)
							{
								rows.add(new ArrayList<>()); // keep row positions for blank rows
							}
						}
						break;
					case "c":
						String ref = r.getAttributeValue(null, "r");
						col = ref == null ? (row == null ? 0 : row.size()) : columnIndex(ref);
						type = r.getAttributeValue(null, "t");
						value = null;
						break;
					case "v":
						value = new StringBuilder(r.getElementText());
						break;
					case "t": // inline string text
						if (value == null)
						{
							value = new StringBuilder();
						}
						value.append(r.getElementText());
						break;
					default:
				}
			}
			else if (ev == XMLStreamConstants.END_ELEMENT)
			{
				if ("c".equals(r.getLocalName()) && row != null && col >= 0)
				{
					String text = value == null ? null : value.toString();
					if (text != null && "s".equals(type))
					{
						int idx = Integer.parseInt(text.trim());
						if (idx < 0 || idx >= inShared.size())
						{
							throw new SheetException("The .xlsx file references a missing shared string");
						}
						text = inShared.get(idx);
					}
					while (row.size() <= col)
					{
						row.add(null);
					}
					row.set(col, text);
				}
				else if ("row".equals(r.getLocalName()) && row != null)
				{
					rows.add(row);
					row = null;
				}
			}
		}
		return rows;
	}

	/** "AB12" -> 27 */
	protected static int columnIndex(String inRef)
	{
		int n = 0;
		for (int i = 0; i < inRef.length(); i++)
		{
			char c = inRef.charAt(i);
			if (c < 'A' || c > 'Z')
			{
				break;
			}
			n = n * 26 + (c - 'A' + 1);
		}
		return n - 1;
	}

	// ---- csv ----

	/** RFC 4180 style; delimiter , or ; (whichever the header uses more); UTF-8 with Windows-1252 fallback */
	public static List<List<String>> readCsv(byte[] inBody)
	{
		String text = decode(inBody);
		if (text.startsWith("﻿"))
		{
			text = text.substring(1);
		}
		int firstLine = text.indexOf('\n') < 0 ? text.length() : text.indexOf('\n');
		String head = text.substring(0, firstLine);
		char delim = head.chars().filter(c -> c == ';').count() > head.chars().filter(c -> c == ',').count() ? ';' : ',';

		List<List<String>> rows = new ArrayList<>();
		List<String> row = new ArrayList<>();
		StringBuilder cell = new StringBuilder();
		boolean quoted = false;
		for (int i = 0; i < text.length(); i++)
		{
			char c = text.charAt(i);
			if (quoted)
			{
				if (c == '"')
				{
					if (i + 1 < text.length() && text.charAt(i + 1) == '"')
					{
						cell.append('"');
						i++;
					}
					else
					{
						quoted = false;
					}
				}
				else
				{
					cell.append(c);
				}
			}
			else if (c == '"')
			{
				quoted = true;
			}
			else if (c == delim)
			{
				row.add(emptyToNull(cell));
				cell.setLength(0);
			}
			else if (c == '\n' || c == '\r')
			{
				if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n')
				{
					i++;
				}
				row.add(emptyToNull(cell));
				cell.setLength(0);
				rows.add(row);
				row = new ArrayList<>();
			}
			else
			{
				cell.append(c);
			}
		}
		if (cell.length() > 0 || !row.isEmpty())
		{
			row.add(emptyToNull(cell));
			rows.add(row);
		}
		return rows;
	}

	protected static String emptyToNull(StringBuilder inCell)
	{
		return inCell.length() == 0 ? null : inCell.toString();
	}

	protected static String decode(byte[] inBody)
	{
		try
		{
			return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(inBody)).toString();
		}
		catch (CharacterCodingException ex)
		{
			return new String(inBody, Charset.forName("windows-1252"));
		}
	}
}
