package io.freemytv;

import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.tv.TvContract;
import android.media.tv.TvContract.Channels;
import android.media.tv.TvContract.Programs;
import android.net.Uri;
import android.os.CancellationSignal;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Read-only. The receiver owns the scan, visibility flags, locks, logos and schedule. */
final class AirSource {
    private final ContentResolver resolver;
    final String input;
    private final CancellationSignal cancel = new CancellationSignal();

    static boolean supported(String input) {
        return input != null && input.startsWith("com.tcl.tvinput/.TunerInputService/HW");
    }

    AirSource(ContentResolver resolver, String input) {
        this.resolver = resolver;
        this.input = input;
    }

    void close() { cancel.cancel(); }
    boolean closed() { return cancel.isCanceled(); }

    List<AirLineup.Channel> stations() {
        List<AirLineup.Channel> stations = new ArrayList<>();
        if (!supported(input)) return stations;
        String[] cols = { Channels._ID, Channels.COLUMN_DISPLAY_NUMBER, Channels.COLUMN_DISPLAY_NAME,
                Channels.COLUMN_INPUT_ID, Channels.COLUMN_TYPE, Channels.COLUMN_SERVICE_TYPE,
                Channels.COLUMN_BROWSABLE, Channels.COLUMN_LOCKED };
        try (Cursor rows = resolver.query(TvContract.buildChannelsUriForInput(input), cols, null, null, null, cancel)) {
            while (rows != null && rows.moveToNext()) {
                if (!input.equals(rows.getString(3)) || !(Channels.TYPE_ISDB_T.equals(rows.getString(4))
                        || Channels.TYPE_ISDB_TB.equals(rows.getString(4)))
                        || !Channels.SERVICE_TYPE_AUDIO_VIDEO.equals(rows.getString(5))
                        || rows.getInt(6) != 1 || rows.isNull(7) || rows.getInt(7) != 0
                        || rows.isNull(1) || rows.getString(1).trim().isEmpty()) continue;
                stations.add(new AirLineup.Channel(rows.getLong(0), rows.getString(1), rows.getString(2)));
            }
        } catch (RuntimeException unavailable) {
            stations.clear();
            if (!cancel.isCanceled()) AppLog.w("air: channel list unavailable");
        }
        return stations;
    }

    AirLineup.Schedule programs(long id, long now) {
        AirLineup.Schedule guide = new AirLineup.Schedule();
        Uri uri = TvContract.buildProgramsUriForChannel(id, now, now + 6 * 3600000L);
        String[] cols = { Programs.COLUMN_START_TIME_UTC_MILLIS, Programs.COLUMN_END_TIME_UTC_MILLIS,
                Programs.COLUMN_TITLE, Programs.COLUMN_SHORT_DESCRIPTION };
        try (Cursor rows = resolver.query(uri, cols, null, null, null, cancel)) {
            while (rows != null && rows.moveToNext())
                guide.add(new AirLineup.Show(rows.getLong(0), rows.getLong(1), rows.getString(2), rows.getString(3)), now);
        } catch (RuntimeException unavailable) {
            // EPG is optional. An unavailable grid should never prevent tuning.
        }
        return guide;
    }

    Bitmap logo(long id) {
        if (cancel.isCanceled()) return null;
        Uri uri = TvContract.buildChannelLogoUri(id);
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try {
            try (InputStream in = resolver.openInputStream(uri)) { BitmapFactory.decodeStream(in, null, opts); }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = 1;
            while (Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize > 384) opts.inSampleSize *= 2;
            try (InputStream in = resolver.openInputStream(uri)) { return BitmapFactory.decodeStream(in, null, opts); }
        } catch (IOException | RuntimeException unavailable) { return null; }
    }
}
