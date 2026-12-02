using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static class FileNaming
{
    public const string DefaultTemplate = "{name}";
    public static readonly string[] Variables = ["name", "title", "part", "index", "bvid", "id"];
    public static void Validate(string template)
    {
        if (string.IsNullOrWhiteSpace(template)) throw new BiliException("文件名模板不能为空。");
        var rest = Regex.Replace(template, @"\{([^{}]+)\}", m => Variables.Contains(m.Groups[1].Value)
            ? "" : throw new BiliException($"未知的文件名变量：{m.Value}"));
        if (rest.Contains('{') || rest.Contains('}')) throw new BiliException("文件名模板的花括号不完整。");
    }
    public static string Render(MediaItem item, string template = DefaultTemplate, string? custom = null, string extension = ".mp4")
    {
        if (custom != null) return Normalize(custom, extension);
        Validate(template);
        if (item.Netease != null)
        {
            var neteaseName = string.IsNullOrWhiteSpace(item.Netease.Artist)
                ? item.Title
                : $"{item.Netease.Artist} - {item.Title}";
            if (item.PlaylistId != null) neteaseName = $"{item.Index:D2} {neteaseName}";
            var neteaseValues = new Dictionary<string, string> { ["name"] = neteaseName, ["title"] = item.Title,
                ["part"] = item.PartTitle, ["index"] = item.Index.ToString(), ["bvid"] = item.Bvid, ["id"] = item.Id };
            return Normalize(Regex.Replace(template, @"\{([^{}]+)\}", m => neteaseValues[m.Groups[1].Value]), extension);
        }
        var part = item.PartTitle.Trim();
        var name = item.X != null ? $"{item.Title} {part}" : item.PlaylistId != null ? $"{item.Index:D2} {item.Title}" : item.PartCount > 1 || item.Kind != MediaKind.Video
            ? $"{item.Title} P{item.Index}" + (part.Length == 0 || part == item.Title.Trim() ? "" : " " + part)
            : item.Title;
        var values = new Dictionary<string, string> { ["name"] = name, ["title"] = item.Title,
            ["part"] = item.PartTitle, ["index"] = item.Index.ToString(), ["bvid"] = item.Bvid, ["id"] = item.YoutubeId ?? item.Id };
        return Normalize(Regex.Replace(template, @"\{([^{}]+)\}", m => values[m.Groups[1].Value]), extension);
    }
    public static string Normalize(string value, string extension = ".mp4")
    {
        value = value.Trim();
        if (value.EndsWith(extension, StringComparison.OrdinalIgnoreCase)) value = value[..^extension.Length];
        value = Regex.Replace(value, "[\\p{Cc}<>:\"/\\\\|?*]", "_").Trim().TrimEnd('.', ' ');
        value = string.Concat(value.EnumerateRunes().Take(100).Select(r => r.ToString())).TrimEnd('.', ' ');
        if (string.IsNullOrWhiteSpace(value)) value = "video";
        if (Regex.IsMatch(value.Split('.')[0], @"^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$", RegexOptions.IgnoreCase)) value = "_" + value;
        return value + extension;
    }
    public static string MoveUnique(string staging, string directory, string filename) => MoveUnique(staging, directory, filename, null);

    internal static string MoveUnique(string staging, string directory, string filename, string? sidecarExtension)
    {
        var stem = Path.GetFileNameWithoutExtension(filename);
        for (var n = 0; ; n++)
        {
            var path = Path.Combine(directory, n == 0 ? filename : $"{stem} ({n}){Path.GetExtension(filename)}");
            if (sidecarExtension != null && Path.Exists(Path.ChangeExtension(path, sidecarExtension))) continue;
            try { File.Move(staging, path, false); return path; }
            catch (IOException) when (File.Exists(path)) { }
        }
    }
}
