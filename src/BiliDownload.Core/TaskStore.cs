using Microsoft.Data.Sqlite;
using System.Text.Json;

namespace BiliDownload.Core;

public sealed class TaskStore
{
    private readonly string connectionString;
    private readonly SemaphoreSlim gate = new(1);
    public TaskStore(string directory)
    {
        Directory.CreateDirectory(directory);
        connectionString = new SqliteConnectionStringBuilder { DataSource = Path.Combine(directory, "tasks.db") }.ToString();
        using var db = Open();
        using var cmd = db.CreateCommand();
        cmd.CommandText = "CREATE TABLE IF NOT EXISTS tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL)";
        cmd.ExecuteNonQuery();
    }
    private SqliteConnection Open() { var db = new SqliteConnection(connectionString); db.Open(); return db; }
    public IReadOnlyList<DownloadTaskData> Load()
    {
        using var db = Open(); using var cmd = db.CreateCommand(); cmd.CommandText = "SELECT data FROM tasks";
        using var reader = cmd.ExecuteReader(); var list = new List<DownloadTaskData>();
        while (reader.Read()) if (JsonSerializer.Deserialize<DownloadTaskData>(reader.GetString(0)) is { } item) list.Add(item);
        return list;
    }
    public Task SaveAsync(DownloadTaskData item) => SaveBatchAsync([item]);

    internal async Task SaveBatchAsync(IReadOnlyList<DownloadTaskData> items)
    {
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open(); using var cmd = db.CreateCommand();
            using var transaction = items.Count > 1 ? db.BeginTransaction() : null;
            cmd.Transaction = transaction;
            cmd.CommandText = "INSERT INTO tasks(id,data) VALUES($id,$data) ON CONFLICT(id) DO UPDATE SET data=$data";
            var id = cmd.Parameters.Add("$id", SqliteType.Text);
            var data = cmd.Parameters.Add("$data", SqliteType.Text);
            foreach (var item in items)
            {
                id.Value = item.Id.ToString();
                data.Value = JsonSerializer.Serialize(item);
                cmd.ExecuteNonQuery();
            }
            transaction?.Commit();
        }
        finally { gate.Release(); }
    }
    public Task DeleteAsync(Guid id) => DeleteBatchAsync([id]);

    internal async Task DeleteBatchAsync(IReadOnlyList<Guid> ids)
    {
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open(); using var cmd = db.CreateCommand();
            using var transaction = ids.Count > 1 ? db.BeginTransaction() : null;
            cmd.Transaction = transaction;
            cmd.CommandText = "DELETE FROM tasks WHERE id=$id";
            var id = cmd.Parameters.Add("$id", SqliteType.Text);
            foreach (var item in ids)
            {
                id.Value = item.ToString();
                cmd.ExecuteNonQuery();
            }
            transaction?.Commit();
        }
        finally { gate.Release(); }
    }
}
