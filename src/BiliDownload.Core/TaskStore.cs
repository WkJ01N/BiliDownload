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
        cmd.CommandText = """
            CREATE TABLE IF NOT EXISTS tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS recycle_bin (id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL, data TEXT NOT NULL);
            """;
        cmd.ExecuteNonQuery();
    }
    private SqliteConnection Open() { var db = new SqliteConnection(connectionString); db.Open(); return db; }
    public IReadOnlyList<DownloadTaskData> Load()
    {
        using var db = Open(); using var cmd = db.CreateCommand(); cmd.CommandText = "SELECT id, data FROM tasks";
        using var reader = cmd.ExecuteReader(); var list = new List<DownloadTaskData>();
        while (reader.Read())
        {
            try
            {
                if (reader.GetValue(0) is string key && Guid.TryParse(key, out var id) &&
                    reader.GetValue(1) is string json && JsonSerializer.Deserialize<DownloadTaskData>(json) is
                        { Item.Id: not null, Directory: not null, AudioOutput: not { Track: null } } item &&
                    item.Id == id && Enum.IsDefined(item.State) && double.IsFinite(item.Progress))
                    list.Add(item);
            }
            catch (JsonException)
            {
                // Leave the damaged row intact for recovery. Other downloads are independent.
                System.Diagnostics.Trace.TraceWarning("Skipping invalid JSON in the download database.");
            }
        }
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

    public IReadOnlyList<RecycledTaskData> LoadRecycleBin()
    {
        using var db = Open(); using var cmd = db.CreateCommand();
        cmd.CommandText = "SELECT id, deleted_at, data FROM recycle_bin ORDER BY deleted_at DESC";
        using var reader = cmd.ExecuteReader();
        var list = new List<RecycledTaskData>();
        while (reader.Read())
        {
            try
            {
                if (reader.GetValue(0) is string key && Guid.TryParse(key, out var id) &&
                    !reader.IsDBNull(1) && reader.GetValue(2) is string json &&
                    JsonSerializer.Deserialize<DownloadTaskData>(json) is
                        { Item.Id: not null, Directory: not null, AudioOutput: not { Track: null } } item &&
                    item.Id == id && Enum.IsDefined(item.State) && double.IsFinite(item.Progress))
                {
                    var deletedAtMs = reader.GetInt64(1);
                    list.Add(new RecycledTaskData(item with { State = DownloadState.Completed }, DateTimeOffset.FromUnixTimeMilliseconds(deletedAtMs)));
                }
            }
            catch (JsonException)
            {
                System.Diagnostics.Trace.TraceWarning("Skipping invalid JSON in the recycle bin table.");
            }
        }
        return list;
    }

    internal async Task MoveToRecycleBinAsync(IReadOnlyList<RecycledTaskData> items)
    {
        if (items.Count == 0) return;
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open();
            using var transaction = db.BeginTransaction();
            using var deleteCmd = db.CreateCommand();
            deleteCmd.Transaction = transaction;
            deleteCmd.CommandText = "DELETE FROM tasks WHERE id=$id";
            var deleteId = deleteCmd.Parameters.Add("$id", SqliteType.Text);

            using var insertCmd = db.CreateCommand();
            insertCmd.Transaction = transaction;
            insertCmd.CommandText = "INSERT INTO recycle_bin(id,deleted_at,data) VALUES($id,$deletedAt,$data) ON CONFLICT(id) DO UPDATE SET deleted_at=$deletedAt, data=$data";
            var insertId = insertCmd.Parameters.Add("$id", SqliteType.Text);
            var deletedAt = insertCmd.Parameters.Add("$deletedAt", SqliteType.Integer);
            var data = insertCmd.Parameters.Add("$data", SqliteType.Text);

            foreach (var item in items)
            {
                var key = item.Task.Id.ToString();
                deleteId.Value = key;
                deleteCmd.ExecuteNonQuery();
                insertId.Value = key;
                deletedAt.Value = item.DeletedAt.ToUnixTimeMilliseconds();
                data.Value = JsonSerializer.Serialize(item.Task);
                insertCmd.ExecuteNonQuery();
            }
            transaction.Commit();
        }
        finally { gate.Release(); }
    }

    internal async Task RestoreFromRecycleBinAsync(IReadOnlyList<(Guid RecycledId, DownloadTaskData Restored)> items)
    {
        if (items.Count == 0) return;
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open();
            using var transaction = db.BeginTransaction();
            using var deleteCmd = db.CreateCommand();
            deleteCmd.Transaction = transaction;
            deleteCmd.CommandText = "DELETE FROM recycle_bin WHERE id=$id";
            var deleteId = deleteCmd.Parameters.Add("$id", SqliteType.Text);

            using var insertCmd = db.CreateCommand();
            insertCmd.Transaction = transaction;
            insertCmd.CommandText = "INSERT INTO tasks(id,data) VALUES($id,$data) ON CONFLICT(id) DO UPDATE SET data=$data";
            var insertId = insertCmd.Parameters.Add("$id", SqliteType.Text);
            var data = insertCmd.Parameters.Add("$data", SqliteType.Text);

            foreach (var (recycledId, restored) in items)
            {
                deleteId.Value = recycledId.ToString();
                deleteCmd.ExecuteNonQuery();
                insertId.Value = restored.Id.ToString();
                data.Value = JsonSerializer.Serialize(restored);
                insertCmd.ExecuteNonQuery();
            }
            transaction.Commit();
        }
        finally { gate.Release(); }
    }

    internal async Task DeleteFromRecycleBinAsync(IReadOnlyList<Guid> ids)
    {
        if (ids.Count == 0) return;
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open();
            using var transaction = ids.Count > 1 ? db.BeginTransaction() : null;
            using var cmd = db.CreateCommand();
            cmd.Transaction = transaction;
            cmd.CommandText = "DELETE FROM recycle_bin WHERE id=$id";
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

    internal async Task ClearRecycleBinAsync()
    {
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open();
            using var cmd = db.CreateCommand();
            cmd.CommandText = "DELETE FROM recycle_bin";
            cmd.ExecuteNonQuery();
        }
        finally { gate.Release(); }
    }

    internal async Task PurgeExpiredRecycleBinAsync(DateTimeOffset cutoff)
    {
        await gate.WaitAsync().ConfigureAwait(false);
        try
        {
            using var db = Open();
            using var cmd = db.CreateCommand();
            cmd.CommandText = "DELETE FROM recycle_bin WHERE deleted_at <= $cutoff";
            cmd.Parameters.AddWithValue("$cutoff", cutoff.ToUnixTimeMilliseconds());
            cmd.ExecuteNonQuery();
        }
        finally { gate.Release(); }
    }
}
