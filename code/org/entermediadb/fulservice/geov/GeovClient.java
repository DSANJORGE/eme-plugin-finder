package org.entermediadb.fulservice.geov;

import java.io.File;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;

/**
 * Read-only client for the GeoVictoria report portal (gvportal.geovictoria.com). See fulservice/GeoV.txt.
 *
 * It does NOT log in: the login page is protected by reCAPTCHA Enterprise and we never bypass CAPTCHA.
 * An operator logs in with a browser and hands the gvportal session cookie to the server (env
 * GEOV_SESSION_COOKIE, or the session file written by FulserviceGeovModule.session). The cookie is never logged.
 *
 * Only the endpoints approved for this import are callable (ALLOWED_PATHS). The 20-Nov-2026 incident came
 * from a scraper pressing the wrong link, so anything else is refused here, before any request is sent.
 */
public class GeovClient
{
	public static final String COOKIE_ENV = "GEOV_SESSION_COOKIE";
	public static final String BASE_URL_ENV = "FULSERVICE_GEOV_PORTAL_URL";
	public static final String DEFAULT_BASE_URL = "https://gvportal.geovictoria.com";

	public static final String PATH_GENERATE = "/Report/GenerateReport";
	public static final String PATH_STATUS = "/Report/CheckReportStatus?area=Reports";
	public static final String PATH_DOWNLOAD = "/Report/DownloadFile";
	/** The portal's own link resolver for the encrypted status token (used only as a download fallback) */
	public static final String PATH_DRAWIT = "/toast/DrawIt";
	protected static final Set<String> ALLOWED_PATHS = Set.of(PATH_GENERATE, PATH_STATUS, PATH_DOWNLOAD, PATH_DRAWIT);

	protected static final Pattern DOWNLOAD_HREF = Pattern.compile("href=\"(/Report/DownloadFile\\?[^\"]+)\"");

	protected final HttpClient fieldHttp = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).build();
	protected final String fieldBaseUrl;
	protected final File fieldSessionFile;

	/** @param inSessionFile where FulserviceGeovModule.session stores the cookie; may be null */
	public GeovClient(File inSessionFile)
	{
		fieldSessionFile = inSessionFile;
		String base = System.getenv(BASE_URL_ENV);
		fieldBaseUrl = (base == null || base.isBlank()) ? DEFAULT_BASE_URL : base.replaceAll("/+$", "");
	}

	public boolean isConfigured()
	{
		String c = cookie();
		return c != null && !c.isBlank();
	}

	/** Env wins over the session file; read fresh each call so a refreshed cookie needs no restart */
	protected String cookie()
	{
		String env = System.getenv(COOKIE_ENV);
		if (env != null && !env.isBlank())
		{
			return env.trim();
		}
		if (fieldSessionFile != null && fieldSessionFile.isFile())
		{
			try
			{
				return Files.readString(fieldSessionFile.toPath(), StandardCharsets.UTF_8).trim();
			}
			catch (Exception ex)
			{
				return null;
			}
		}
		return null;
	}

	/**
	 * Asks the portal to build the attendance Excel. Sent exactly once and never retried: a retry could
	 * create a duplicate report on GeoVictoria's side.
	 *
	 * @param inDateRange "dd/MM/yyyy - dd/MM/yyyy"
	 * @return the report guid
	 */
	public String generateReport(String inDateRange) throws GeovException
	{
		Map<String, String> form = new LinkedHashMap<>();
		form.put("SelectionMode", "ALL");
		form.put("SelectedUsers", "");
		form.put("SelectedFolders", "");
		form.put("SelectedGroups", "");
		form.put("CustomFilterId", "");
		form.put("BaseFilterDate", inDateRange);
		form.put("SortMode", "GROUP");
		form.put("Section", "Reports");
		form.put("MenuId", "AttendanceBook");
		form.put("ReportType", "EXCEL");
		HttpResponse<byte[]> res = sendOnce(PATH_GENERATE, form, null);
		JSONObject json = parseJson(res.body());
		Object guid = json.get("guid");
		if (guid == null || guid.toString().isBlank())
		{
			Object msg = json.get("message");
			throw new GeovException("no_guid", "GenerateReport returned no guid" + (msg == null || msg.toString().isBlank() ? "" : ": " + msg));
		}
		return guid.toString();
	}

	/** @return {"percentage": n, "url": "ENCRYPTED"}; retried on 429/5xx/network (read-only) */
	public JSONObject checkStatus(String inGuid) throws GeovException
	{
		Map<String, String> form = new LinkedHashMap<>();
		form.put("ReportGuid", inGuid);
		form.put("Section", "Reports");
		form.put("MenuId", "AttendanceBook");
		form.put("ReportType", "EXCEL");
		return parseJson(sendWithRetry(PATH_STATUS, form, null).body());
	}

	/**
	 * Downloads the finished report. Tries DownloadFile?encryptedUrl=... directly (GeoV.txt); if the body is
	 * not an xlsx, resolves the token through /toast/DrawIt (how the portal UI builds the link) and retries once.
	 */
	public byte[] download(String inEncryptedUrl) throws GeovException
	{
		String q = "?encryptedUrl=" + URLEncoder.encode(inEncryptedUrl, StandardCharsets.UTF_8);
		byte[] body = sendWithRetry(PATH_DOWNLOAD, null, q).body();
		if (isXlsx(body))
		{
			return body;
		}
		Map<String, String> form = new LinkedHashMap<>(); // same fields the portal's success toast posts
		form.put("toastType", "Success");
		form.put("title", "Exitoso");
		form.put("message", "x");
		form.put("autoHide", "False");
		form.put("url", inEncryptedUrl);
		String html = new String(sendWithRetry(PATH_DRAWIT, form, null).body(), StandardCharsets.UTF_8);
		Matcher m = DOWNLOAD_HREF.matcher(html);
		if (!m.find())
		{
			throw new GeovException("download_format", "Download was not an xlsx and DrawIt returned no download link");
		}
		String href = m.group(1).replace("&amp;", "&");
		body = sendWithRetry(PATH_DOWNLOAD, null, href.substring(PATH_DOWNLOAD.length())).body();
		if (!isXlsx(body))
		{
			throw new GeovException("download_format", "Download was not an xlsx (" + body.length + " bytes)");
		}
		return body;
	}

	/** xlsx is a zip: "PK\3\4" */
	public static boolean isXlsx(byte[] inBody)
	{
		return inBody != null && inBody.length > 4 && inBody[0] == 'P' && inBody[1] == 'K' && inBody[2] == 3 && inBody[3] == 4;
	}

	protected JSONObject parseJson(byte[] inBody) throws GeovException
	{
		String text = new String(inBody, StandardCharsets.UTF_8).trim();
		if (text.startsWith("<"))
		{
			throw new GeovException("session_expired", "GeoVictoria returned an HTML page instead of JSON (session expired?)");
		}
		try
		{
			return (JSONObject) new JSONParser().parse(text);
		}
		catch (Exception ex)
		{
			throw new GeovException("bad_json", "GeoVictoria returned an unreadable body");
		}
	}

	protected HttpResponse<byte[]> sendWithRetry(String inPath, Map<String, String> inForm, String inQuery) throws GeovException
	{
		GeovException last = null;
		for (int attempt = 1; attempt <= 3; attempt++)
		{
			try
			{
				return sendOnce(inPath, inForm, inQuery);
			}
			catch (GeovException ex)
			{
				if (!ex.isTransient())
				{
					throw ex;
				}
				last = ex;
			}
			sleep(1000L * attempt * attempt);
		}
		throw last;
	}

	/** One request to an allowlisted path. POST when inForm is not null, GET otherwise. */
	protected HttpResponse<byte[]> sendOnce(String inPath, Map<String, String> inForm, String inQuery) throws GeovException
	{
		if (!ALLOWED_PATHS.contains(inPath))
		{
			throw new GeovException("not_allowed", "Refusing to call a GeoVictoria path outside the approved list: " + inPath);
		}
		String cookie = cookie();
		if (cookie == null || cookie.isBlank())
		{
			throw new GeovException("no_session", "No GeoVictoria session cookie (set " + COOKIE_ENV + " or POST it to agentjob/geov/session)");
		}
		URI uri = URI.create(fieldBaseUrl + inPath + (inQuery == null ? "" : inQuery));
		HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60))
				.header("Cookie", cookie)
				.header("X-Requested-With", "XMLHttpRequest")
				.header("Referer", fieldBaseUrl + "/")
				.header("User-Agent", "Mozilla/5.0 (compatible; FulserviceSync)");
		if (inForm != null)
		{
			String body = inForm.entrySet().stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
			b.header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8").POST(HttpRequest.BodyPublishers.ofString(body));
		}
		else
		{
			b.GET();
		}
		HttpResponse<byte[]> res;
		try
		{
			res = fieldHttp.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
		}
		catch (InterruptedException ex)
		{
			Thread.currentThread().interrupt();
			throw new GeovException("interrupted", "Import interrupted");
		}
		catch (Exception ex)
		{
			throw new GeovException("network", "GeoVictoria request failed: " + ex.getClass().getSimpleName());
		}
		int code = res.statusCode();
		if (code == 200)
		{
			return res;
		}
		if ((code >= 300 && code < 400) || code == 401 || code == 403)
		{
			throw new GeovException("session_expired", "GeoVictoria session is not valid (HTTP " + code + "); log in again and refresh the cookie");
		}
		throw new GeovException("http_" + code, "GeoVictoria returned HTTP " + code + " for " + inPath);
	}

	protected static void sleep(long inMillis) throws GeovException
	{
		try
		{
			Thread.sleep(inMillis);
		}
		catch (InterruptedException ex)
		{
			Thread.currentThread().interrupt();
			throw new GeovException("interrupted", "Import interrupted");
		}
	}

	public static class GeovException extends Exception
	{
		protected final String fieldCode;

		public GeovException(String inCode, String inMessage)
		{
			super(inMessage);
			fieldCode = inCode;
		}

		public String getCode()
		{
			return fieldCode;
		}

		/** network, 429 and 5xx can be retried for read-only calls */
		public boolean isTransient()
		{
			return "network".equals(fieldCode) || "http_429".equals(fieldCode) || fieldCode.matches("http_5\\d\\d");
		}
	}
}
