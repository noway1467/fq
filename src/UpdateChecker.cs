using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

namespace FeiqLight
{
    internal sealed class UpdateChecker
    {
        internal Version Version;
        internal string Page;
        internal string Notes = "";
        private const int MaxNotesLength = 4000;

        internal static string NormalizeNotes(string raw)
        {
            if (String.IsNullOrWhiteSpace(raw)) return "";
            string normalized = raw.Replace("\r\n", "\n").Replace('\r', '\n');
            var lines = new List<string>();
            bool previousBlank = true;
            foreach (string entry in normalized.Split('\n'))
            {
                string line = entry.TrimEnd();
                if (line.Trim().Length == 0)
                {
                    if (!previousBlank)
                    {
                        lines.Add("");
                        previousBlank = true;
                    }
                    continue;
                }
                line = Regex.Replace(line, @"^\s*#{1,6}\s+", "");
                line = Regex.Replace(line, @"^(\s*)[-*+]\s+", "$1• ");
                line = Regex.Replace(line, @"\[([^\[\]]+)\]\(https?://[^)\s]+\)", "$1");
                line = Regex.Replace(line, @"\*\*([^*\n]+?)\*\*", "$1");
                line = Regex.Replace(line, @"`([^`\n]+?)`", "$1");
                lines.Add(line);
                previousBlank = false;
            }
            while (lines.Count > 0 && lines[lines.Count - 1].Length == 0) lines.RemoveAt(lines.Count - 1);
            string text = String.Join("\n", lines);
            if (text.Length > MaxNotesLength)
            {
                int cut = MaxNotesLength - 1;
                if (cut > 0 && Char.IsHighSurrogate(text[cut - 1])) cut--;
                text = text.Substring(0, cut).TrimEnd() + "…";
            }
            return text;
        }

        internal static UpdateChecker Parse(string content)
        {
            var release = new JavaScriptSerializer { MaxJsonLength = 1048576 }.Deserialize<Dictionary<string, object>>(content);
            object tag, page, draft, preview, body;
            if (release == null || !release.TryGetValue("tag_name", out tag) || !(tag is string) ||
                !release.TryGetValue("html_url", out page) || !(page is string) ||
                release.TryGetValue("draft", out draft) && (!(draft is bool) || (bool)draft) ||
                release.TryGetValue("prerelease", out preview) && (!(preview is bool) || (bool)preview))
                throw new IOException("更新信息无效，请稍后重试。");
            Match number = Regex.Match((string)tag, @"^v?(\d+\.\d+\.\d+)(?:-[A-Za-z0-9.]+)?$");
            Version version;
            if (!number.Success || !System.Version.TryParse(number.Groups[1].Value, out version) ||
                !((string)page).StartsWith(AboutDialog.RepositoryUrl + "/releases/tag/", StringComparison.Ordinal))
                throw new IOException("更新信息无效，请稍后重试。");
            string notes = release.TryGetValue("body", out body) && body is string
                ? NormalizeNotes((string)body)
                : "";
            return new UpdateChecker { Version = version, Page = (string)page, Notes = notes };
        }
        internal static UpdateChecker Check()
        {
            string repository = new Uri(AboutDialog.RepositoryUrl).AbsolutePath;
            // WebRequest 创建时会捕获协议；旧 CLR 的 SSL3 默认值不能带入这次 HTTPS 请求。
            ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
            var request = (HttpWebRequest)WebRequest.Create("https://api.github.com/repos" + repository + "/releases/latest");
            request.Method = "GET"; request.UserAgent = "FeiQ-Update"; request.Accept = "application/vnd.github+json";
            request.Timeout = 10000; request.ReadWriteTimeout = 10000; request.AllowAutoRedirect = false;
            using (var deadline = new System.Threading.Timer(_ => request.Abort(), null, 15000, System.Threading.Timeout.Infinite))
            try
            {
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var input = response.GetResponseStream())
                using (var data = new MemoryStream())
                {
                    byte[] buffer = new byte[8192]; int count;
                    while ((count = input.Read(buffer, 0, buffer.Length)) > 0)
                    {
                        if (data.Length + count > 1048576) throw new IOException("更新信息过大，请稍后重试。");
                        data.Write(buffer, 0, count);
                    }
                    return Parse(new UTF8Encoding(false, true).GetString(data.ToArray()));
                }
            }
            catch (WebException error)
            {
                using (var response = error.Response as HttpWebResponse)
                {
                    if (response != null && response.StatusCode == HttpStatusCode.NotFound) throw new IOException("暂时没有已发布的版本。");
                    if (response != null && ((int)response.StatusCode == 403 || (int)response.StatusCode == 429)) throw new IOException("检查更新过于频繁，请稍后重试。");
                }
                throw new IOException("无法检查更新，请检查网络后重试。", error);
            }
        }
    }
}
