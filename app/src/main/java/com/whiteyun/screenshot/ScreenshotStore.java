package com.whiteyun.screenshot;

import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Names and places saved pictures like Android's own screenshots, so that all of them sort together. */
final class ScreenshotStore {
    // Without a gallery permission Android returns only pictures saved by this app, in any folder.
    static final String HISTORY_SELECTION = MediaStore.Images.Media.DISPLAY_NAME + " NOT LIKE ? AND "
            + MediaStore.Images.Media.DISPLAY_NAME + " NOT LIKE ?";
    static final String[] HISTORY_SELECTION_ARGS = {"%_original_%", "WhiteYunOriginal_%"};

    private static final String PREFERENCES = "whiteyun_saved_pictures";
    private static final String KEY_FOLDER = "folder";
    private static final String STORAGE_AUTHORITY = "com.android.externalstorage.documents";
    private static final String PRIMARY = "primary";
    private static final Pattern CAPTURE_TIME = Pattern.compile("_(\\d{8})_(\\d{6})");

    private ScreenshotStore() {
    }

    /** The name Android gives a screenshot, without extension. The time comes from the name of the source file. */
    static String baseName(File source) {
        Matcher time = CAPTURE_TIME.matcher(source == null ? "" : source.getName());
        return "Screenshot_" + (time.find()
                ? time.group(1) + "-" + time.group(2)
                : new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()));
    }

    /** Where to save now, as "volume:path" like in the folder picker. A missing SD card is replaced by the default. */
    static String folder(Context context) {
        String chosen = preferences(context).getString(KEY_FOLDER, null);
        return chosen != null && isAvailable(context, chosen) ? chosen : defaultFolder();
    }

    /** The name MediaStore uses for the volume. */
    static String volume(String folder) {
        String volume = folder.substring(0, folder.indexOf(':'));
        return PRIMARY.equals(volume) ? MediaStore.VOLUME_EXTERNAL_PRIMARY : volume.toLowerCase(Locale.ROOT);
    }

    static String path(String folder) {
        return folder.substring(folder.indexOf(':') + 1);
    }

    static boolean isDefaultFolder(Context context) {
        return !preferences(context).contains(KEY_FOLDER);
    }

    static void resetFolder(Context context) {
        preferences(context).edit().remove(KEY_FOLDER).apply();
    }

    /** Returns false if MediaStore cannot save pictures in the chosen folder. */
    static boolean setFolder(Context context, Uri tree) {
        String folder = STORAGE_AUTHORITY.equals(tree.getAuthority())
                ? folderFromTreeId(DocumentsContract.getTreeDocumentId(tree))
                : null;
        if (folder == null || !isAvailable(context, folder) || !acceptsPictures(context, folder)) {
            return false;
        }
        if (folder.equals(defaultFolder())) {
            resetFolder(context);
        } else {
            preferences(context).edit().putString(KEY_FOLDER, folder).apply();
        }
        return true;
    }

    static String folderFromTreeId(String treeId) {
        int colon = treeId.indexOf(':');
        if (colon <= 0 || treeId.contains("/.")) {
            return null;
        }
        String path = treeId.substring(colon + 1);
        for (String top : new String[]{Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DCIM}) {
            // An SD card may spell the folder differently, but MediaStore accepts only its own spelling.
            if (path.equalsIgnoreCase(top) || path.toLowerCase(Locale.ROOT).startsWith(top.toLowerCase(Locale.ROOT) + "/")) {
                return treeId.substring(0, colon + 1) + top + path.substring(top.length());
            }
        }
        return null;
    }

    /** Where the folder picker opens. */
    static Uri pickerStart(Context context) {
        String folder = folder(context);
        if (folder.startsWith(PRIMARY + ":")
                && !new File(Environment.getExternalStorageDirectory(), path(folder)).isDirectory()) {
            folder = folder.split("/", 2)[0];
        }
        return DocumentsContract.buildDocumentUri(STORAGE_AUTHORITY, folder);
    }

    static String displayName(Context context) {
        String folder = folder(context);
        for (StorageVolume storage : context.getSystemService(StorageManager.class).getStorageVolumes()) {
            if (!storage.isPrimary() && volume(folder).equalsIgnoreCase(storage.getUuid())) {
                return storage.getDescription(context) + "/" + path(folder);
            }
        }
        return path(folder);
    }

    /** All pictures share one name pattern, so the history needs to know which are not long screenshots. */
    static void rememberKind(Context context, Uri picture, String kind) {
        if (PreviewActivity.RESULT_KIND_SINGLE.equals(kind) || PreviewActivity.RESULT_KIND_WEBPAGE.equals(kind)) {
            preferences(context).edit().putString("kind_" + ContentUris.parseId(picture), kind).apply();
        }
    }

    static String kind(Context context, Uri picture, String name) {
        if (name.startsWith("WhiteYunScreenshot_")) {
            return PreviewActivity.RESULT_KIND_SINGLE;
        }
        if (name.startsWith("WhiteYunWebPage_")) {
            return PreviewActivity.RESULT_KIND_WEBPAGE;
        }
        return preferences(context).getString(
                "kind_" + ContentUris.parseId(picture), PreviewActivity.RESULT_KIND_MANUAL);
    }

    static int kindLabel(String kind) {
        return PreviewActivity.RESULT_KIND_SINGLE.equals(kind) ? R.string.c13_kind_single
                : PreviewActivity.RESULT_KIND_WEBPAGE.equals(kind) ? R.string.c13_kind_webpage
                : R.string.c13_kind_longshot;
    }

    private static String defaultFolder() {
        // Android itself uses Pictures/Screenshots, some manufacturers use DCIM/Screenshots.
        String name = "/" + Environment.DIRECTORY_SCREENSHOTS;
        File storage = Environment.getExternalStorageDirectory();
        boolean dcim = !new File(storage, Environment.DIRECTORY_PICTURES + name).isDirectory()
                && new File(storage, Environment.DIRECTORY_DCIM + name).isDirectory();
        return PRIMARY + ":"
                + (dcim ? Environment.DIRECTORY_DCIM : Environment.DIRECTORY_PICTURES) + name;
    }

    private static boolean isAvailable(Context context, String folder) {
        return MediaStore.getExternalVolumeNames(context).contains(volume(folder));
    }

    /** Tries the folder. In a folder with a .nomedia file Android does not treat pictures as pictures. */
    private static boolean acceptsPictures(Context context, String folder) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, baseName(null) + ".png");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, path(folder));
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        try {
            Uri uri = context.getContentResolver().insert(
                    MediaStore.Images.Media.getContentUri(volume(folder)), values);
            if (uri == null) {
                return false;
            }
            context.getContentResolver().delete(uri, null, null);
            return uri.getPathSegments().contains("images");
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
