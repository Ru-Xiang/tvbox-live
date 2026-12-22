package com.github.tvbox.osc.cache;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.Update;
import android.content.Context;
import android.database.Cursor;

import com.github.tvbox.osc.bean.LiveChannel;

import java.util.List;

/**
 * 直播频道本地数据库
 * 使用 Room 持久化频道数据、测速结果和缓存信息
 */
@Database(entities = {LiveChannel.class, LiveChannelDatabase.Backup.class,
        LiveChannelDatabase.Metric.class, LiveChannelDatabase.PlaybackStat.class}, version = 7, exportSchema = false)
public abstract class LiveChannelDatabase extends RoomDatabase {

    /** 一行一个频道，避免大订阅列表超过 CursorWindow 的单行限制。 */
    @Entity(tableName = "channel_backup")
    public static class Backup {
        @PrimaryKey public int position;
        public String payload;
    }

    @Entity(tableName = "source_metrics", primaryKeys = {"network", "url"})
    public static class Metric {
        @NonNull public String network = "";
        @NonNull public String url = "";
        public String payload;
    }

    /** 每个真实传输地址只保留聚合值，无逐次播放记录。 */
    @Entity(tableName = "playback_stats", primaryKeys = {"network", "url"})
    public static class PlaybackStat {
        @NonNull public String network = "";
        @NonNull public String url = "";
        public long updatedAt;
        public double quality;
        public double weight;
        @androidx.room.ColumnInfo(defaultValue = "0")
        public double penalty;
        // 带时间衰减的累计量。旧版评分作为独立先验，不反推历史卡顿次数。
        @androidx.room.ColumnInfo(defaultValue = "0") public double playedMs;
        @androidx.room.ColumnInfo(defaultValue = "0") public double stalledMs;
        @androidx.room.ColumnInfo(defaultValue = "0") public double stallCount;
        @androidx.room.ColumnInfo(defaultValue = "0") public double startupMs;
        @androidx.room.ColumnInfo(defaultValue = "0") public double startupCount;
        @androidx.room.ColumnInfo(defaultValue = "0") public double failureMass;
        @androidx.room.ColumnInfo(defaultValue = "0") public double legacyMass;
        @androidx.room.ColumnInfo(defaultValue = "0") public double legacyPoints;
    }

    private static final Migration FROM_2 = new Migration(2, 3) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            // 两版 v2 使用了不同的频道列，按实际结构补齐，避免覆盖用户缓存。
            boolean hasResolution;
            boolean hasScore;
            try (Cursor columns = db.query("SELECT * FROM live_channels LIMIT 0")) {
                hasResolution = columns.getColumnIndex("bestResolution") >= 0;
                hasScore = columns.getColumnIndex("bestQualityScore") >= 0;
            }
            if (!hasResolution) db.execSQL("ALTER TABLE live_channels ADD COLUMN bestResolution TEXT");
            if (!hasScore) db.execSQL("ALTER TABLE live_channels ADD COLUMN bestQualityScore INTEGER NOT NULL DEFAULT 0");
            db.execSQL("CREATE TABLE IF NOT EXISTS channel_backup (position INTEGER NOT NULL PRIMARY KEY, payload TEXT)");
            db.execSQL("CREATE TABLE IF NOT EXISTS source_metrics (url TEXT NOT NULL PRIMARY KEY, payload TEXT)");
        }
    };

    private static final Migration FROM_3 = new Migration(3, 4) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            // 旧结果没有可验证的网络归属。保留在独立分区，按正常过期策略淘汰。
            db.execSQL("CREATE TABLE metrics_v4 (network TEXT NOT NULL, url TEXT NOT NULL, payload TEXT, PRIMARY KEY(network,url))");
            db.execSQL("INSERT INTO metrics_v4(network,url,payload) SELECT '',url,payload FROM source_metrics");
            db.execSQL("DROP TABLE source_metrics");
            db.execSQL("ALTER TABLE metrics_v4 RENAME TO source_metrics");
        }
    };

    private static final Migration FROM_4 = new Migration(4, 5) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("CREATE TABLE playback_stats (network TEXT NOT NULL, url TEXT NOT NULL, updatedAt INTEGER NOT NULL, quality REAL NOT NULL, weight REAL NOT NULL, PRIMARY KEY(network,url))");
        }
    };

    private static final Migration FROM_5 = new Migration(5, 6) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN penalty REAL NOT NULL DEFAULT 0");
        }
    };

    private static final Migration FROM_6 = new Migration(6, 7) {
        @Override public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN playedMs REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN stalledMs REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN stallCount REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN startupMs REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN startupCount REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN failureMass REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN legacyMass REAL NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE playback_stats ADD COLUMN legacyPoints REAL NOT NULL DEFAULT 0");
            db.execSQL("UPDATE playback_stats SET legacyMass = weight, legacyPoints = quality * weight");
        }
    };

    private static volatile LiveChannelDatabase instance;

    public abstract LiveChannelDao channelDao();

    public static LiveChannelDatabase getInstance(Context context) {
        if (instance == null) {
            synchronized (LiveChannelDatabase.class) {
                if (instance == null) {
                    instance = Room.databaseBuilder(
                            context.getApplicationContext(),
                            LiveChannelDatabase.class,
                            "live_channels.db"
                    )
                    .addMigrations(FROM_2, FROM_3, FROM_4, FROM_5, FROM_6)
                    .fallbackToDestructiveMigrationFrom(1)
                    .build();
                }
            }
        }
        return instance;
    }

    /**
     * 频道数据访问对象
     */
    @Dao
    public interface LiveChannelDao {

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void insertChannel(LiveChannel channel);

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void insertChannels(List<LiveChannel> channels);

        @Update
        void updateChannel(LiveChannel channel);

        @Delete
        void deleteChannel(LiveChannel channel);

        @Query("DELETE FROM live_channels")
        void deleteAll();

        @Delete
        void removeBackup(List<Backup> rows);

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void saveBackup(List<Backup> rows);

        @Query("SELECT * FROM channel_backup ORDER BY position")
        List<Backup> readBackup();

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void saveMetrics(List<Metric> rows);

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        void savePlayback(PlaybackStat row);

        @Query("SELECT * FROM playback_stats")
        List<PlaybackStat> readPlayback();

        @Delete
        void removePlayback(List<PlaybackStat> rows);

        @Query("SELECT * FROM source_metrics")
        List<Metric> readMetrics();

        @Delete
        void removeMetrics(List<Metric> rows);

        @Query("SELECT * FROM live_channels ORDER BY sortWeight, id")
        List<LiveChannel> getAllChannels();

        @Query("SELECT * FROM live_channels WHERE groupName = :groupName ORDER BY sortWeight")
        List<LiveChannel> getChannelsByGroup(String groupName);

        @Query("SELECT * FROM live_channels WHERE channelName LIKE '%' || :keyword || '%'")
        List<LiveChannel> searchChannels(String keyword);

        @Query("SELECT * FROM live_channels WHERE favorite = 1 ORDER BY sortWeight")
        List<LiveChannel> getFavoriteChannels();

        @Query("SELECT groupName FROM live_channels GROUP BY groupName ORDER BY MIN(sortWeight), MIN(id)")
        List<String> getAllGroupNames();

        @Query("SELECT * FROM live_channels WHERE channelName = :name AND groupName = :group LIMIT 1")
        LiveChannel findChannel(String name, String group);

        @Query("SELECT COUNT(*) FROM live_channels")
        int getChannelCount();

        @Query("SELECT COUNT(*) FROM live_channels WHERE groupName = :groupName")
        int getGroupChannelCount(String groupName);

        @Query("UPDATE live_channels SET favorite = :favorite WHERE id = :channelId")
        void setFavorite(long channelId, boolean favorite);

        @Query("UPDATE live_channels SET lastPlayTime = :time WHERE id = :channelId")
        void updateLastPlayTime(long channelId, long time);

        /** 按 频道名 + 分组 更新播放时间：网络拉取的频道对象 id 恒为 0，按 id 更新不会命中 */
        @Query("UPDATE live_channels SET lastPlayTime = :time WHERE channelName = :name AND groupName = :group")
        void updateLastPlayTimeByName(String name, String group, long time);

        @Query("SELECT * FROM live_channels ORDER BY lastPlayTime DESC LIMIT :limit")
        List<LiveChannel> getRecentChannels(int limit);

        @Query("UPDATE live_channels SET bestSpeed = :speed, lastSpeedTestTime = :time WHERE id = :channelId")
        void updateSpeedInfo(long channelId, double speed, long time);

        @Query("DELETE FROM live_channels WHERE sourceOrigin = :origin")
        void deleteByOrigin(String origin);
    }
}
