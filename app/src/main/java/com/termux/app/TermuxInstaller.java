package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.system.Os;
import android.util.Pair;
import android.view.WindowManager;

import java.lang.reflect.Method;

import com.termux.R;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

/**
 * Install the Termux bootstrap packages if necessary by following the below steps:
 * <p/>
 * (1) If $PREFIX already exist, assume that it is correct and be done. Note that this relies on that we do not create a
 * broken $PREFIX directory below.
 * <p/>
 * (2) A progress dialog is shown with "Installing..." message and a spinner.
 * <p/>
 * (3) A staging directory, $STAGING_PREFIX, is cleared if left over from broken installation below.
 * <p/>
 * (4) The zip file is loaded from a shared library.
 * <p/>
 * (5) The zip, containing entries relative to the $PREFIX, is is downloaded and extracted by a zip input stream
 * continuously encountering zip file entries:
 * <p/>
 * (5.1) If the zip entry encountered is SYMLINKS.txt, go through it and remember all symlinks to setup.
 * <p/>
 * (5.2) For every other zip entry, extract it into $STAGING_PREFIX and set execute permissions if necessary.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";

    /** Performs bootstrap setup if necessary. */
    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        // This will also call Context.getFilesDir(), which should ensure that termux files directory
        // is created if it does not already exist
        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        // Termux can only be run as the primary user (device owner) since only that
        // account has the expected file system paths. Verify that:
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message,
                MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.exitAppWithErrorMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage);
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError);
            //noinspection SdCardPath
            if (PackageUtils.isAppInstalledOnExternalStorage(activity) &&
                !TermuxConstants.TERMUX_FILES_DIR_PATH.equals(activity.getFilesDir().getAbsolutePath().replaceAll("^/data/user/0/", "/data/data/"))) {
                bootstrapErrorMessage += "\n\n" + activity.getString(R.string.bootstrap_error_installed_on_portable_sd,
                    MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            }

            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.showMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage, null);
            return;
        }

        // If prefix directory exists, even if its a symlink to a valid directory and symlink is not broken/dangling
        if (FileUtils.directoryFileExists(TERMUX_PREFIX_DIR_PATH, true)) {
            if (TermuxFileUtils.isTermuxPrefixDirectoryEmpty()) {
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains specific unimportant files.");
            } else {
                whenDone.run();
                return;
            }
        } else if (FileUtils.fileExists(TERMUX_PREFIX_DIR_PATH, false)) {
            Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
        }

        final ProgressDialog progress = ProgressDialog.show(activity, null, activity.getString(R.string.bootstrap_installer_body), true, false);
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing " + TermuxConstants.TERMUX_APP_NAME + " bootstrap packages.");

                    Error error;

                    // Delete prefix staging directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Delete prefix directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix staging directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Extracting bootstrap zip to prefix staging directory \"" + TERMUX_STAGING_PREFIX_DIR_PATH + "\".");

                    final byte[] buffer = new byte[8096];
                    final List<Pair<String, String>> symlinks = new ArrayList<>(50);

                    final byte[] zipBytes = loadZipBytes();
                    try (ZipInputStream zipInput = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                        ZipEntry zipEntry;
                        while ((zipEntry = zipInput.getNextEntry()) != null) {
                            if (zipEntry.getName().equals("SYMLINKS.txt")) {
                                BufferedReader symlinksReader = new BufferedReader(new InputStreamReader(zipInput));
                                String line;
                                while ((line = symlinksReader.readLine()) != null) {
                                    String[] parts = line.split("←");
                                    if (parts.length != 2)
                                        throw new RuntimeException("Malformed symlink line: " + line);
                                    String oldPath = parts[0];
                                    String newPath = TERMUX_STAGING_PREFIX_DIR_PATH + "/" + parts[1];
                                    symlinks.add(Pair.create(oldPath, newPath));

                                    error = ensureDirectoryExists(new File(newPath).getParentFile());
                                    if (error != null) {
                                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                        return;
                                    }
                                }
                            } else {
                                String zipEntryName = zipEntry.getName();
                                File targetFile = new File(TERMUX_STAGING_PREFIX_DIR_PATH, zipEntryName);
                                boolean isDirectory = zipEntry.isDirectory();

                                error = ensureDirectoryExists(isDirectory ? targetFile : targetFile.getParentFile());
                                if (error != null) {
                                    showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                    return;
                                }

                                if (!isDirectory) {
                                    try (FileOutputStream outStream = new FileOutputStream(targetFile)) {
                                        int readBytes;
                                        while ((readBytes = zipInput.read(buffer)) != -1)
                                            outStream.write(buffer, 0, readBytes);
                                    }
                                    if (zipEntryName.startsWith("bin/") || zipEntryName.startsWith("libexec") ||
                                        zipEntryName.startsWith("lib/apt/apt-helper") || zipEntryName.startsWith("lib/apt/methods")) {
                                        //noinspection OctalInteger
                                        Os.chmod(targetFile.getAbsolutePath(), 0700);
                                    }
                                }
                            }
                        }
                    }

                    if (symlinks.isEmpty())
                        throw new RuntimeException("No SYMLINKS.txt encountered");
                    for (Pair<String, String> symlink : symlinks) {
                        Os.symlink(symlink.first, symlink.second);
                    }

                    Logger.logInfo(LOG_TAG, "Moving termux prefix staging to prefix directory.");

                    if (!TERMUX_STAGING_PREFIX_DIR.renameTo(TERMUX_PREFIX_DIR)) {
                        throw new RuntimeException("Moving termux prefix staging to prefix directory failed");
                    }

                    Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully.");

                    // Recreate env file since termux prefix was wiped earlier
                    TermuxShellEnvironment.writeEnvironmentToFile(activity);

                    activity.runOnUiThread(whenDone);

                } catch (final Exception e) {
                    showBootstrapErrorDialog(activity, whenDone, Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)));

                } finally {
                    activity.runOnUiThread(() -> {
                        try {
                            progress.dismiss();
                        } catch (RuntimeException e) {
                            // Activity already dismissed - ignore.
                        }
                    });
                }
            }
        }.start();
    }

    public static void showBootstrapErrorDialog(Activity activity, Runnable whenDone, String message) {
        Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);

        // Send a notification with the exception so that the user knows why bootstrap setup failed
        sendBootstrapCrashReportNotification(activity, message);

        activity.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(activity).setTitle(R.string.bootstrap_error_title).setMessage(R.string.bootstrap_error_body)
                    .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                        dialog.dismiss();
                        activity.finish();
                    })
                    .setPositiveButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                        dialog.dismiss();
                        FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
                    }).show();
            } catch (WindowManager.BadTokenException e1) {
                // Activity already dismissed - ignore.
            }
        });
    }

    private static void sendBootstrapCrashReportNotification(Activity activity, String message) {
        final String title = TermuxConstants.TERMUX_APP_NAME + " Bootstrap Error";

        // Add info of all install Termux plugin apps as well since their target sdk or installation
        // on external/portable sd card can affect Termux app files directory access or exec.
        TermuxCrashUtils.sendCrashReportNotification(activity, LOG_TAG,
            title, null, "## " + title + "\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(activity),
            true, false, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES, true);
    }

    static void setupStorageSymlinks(final Context context) {
        final String LOG_TAG = "termux-storage";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup Storage Error";

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        new Thread() {
            public void run() {
                try {
                    Error error;
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;

                    error = FileUtils.clearDirectory("~/storage", storageDir.getAbsolutePath());
                    if (error != null) {
                        Logger.logErrorAndShowToast(context, LOG_TAG, error.getMessage());
                        Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                        TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                            "## " + title + "\n\n" + Error.getErrorMarkdownString(error),
                            true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

                    // Get primary storage root "/storage/emulated/0" symlink
                    File sharedDir = Environment.getExternalStorageDirectory();
                    Os.symlink(sharedDir.getAbsolutePath(), new File(storageDir, "shared").getAbsolutePath());

                    File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                    Os.symlink(documentsDir.getAbsolutePath(), new File(storageDir, "documents").getAbsolutePath());

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    Os.symlink(downloadsDir.getAbsolutePath(), new File(storageDir, "downloads").getAbsolutePath());

                    File dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                    Os.symlink(dcimDir.getAbsolutePath(), new File(storageDir, "dcim").getAbsolutePath());

                    File picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                    Os.symlink(picturesDir.getAbsolutePath(), new File(storageDir, "pictures").getAbsolutePath());

                    File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    Os.symlink(musicDir.getAbsolutePath(), new File(storageDir, "music").getAbsolutePath());

                    File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
                    Os.symlink(moviesDir.getAbsolutePath(), new File(storageDir, "movies").getAbsolutePath());

                    File podcastsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS);
                    Os.symlink(podcastsDir.getAbsolutePath(), new File(storageDir, "podcasts").getAbsolutePath());

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        File audiobooksDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS);
                        Os.symlink(audiobooksDir.getAbsolutePath(), new File(storageDir, "audiobooks").getAbsolutePath());
                    }

                    // Dir 0 should ideally be for primary storage
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/app/ContextImpl.java;l=818

                    // Create "Android/data/com.termux" symlinks
                    File[] dirs = context.getExternalFilesDirs(null);
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "external-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    // Create "Android/media/com.termux" symlinks
                    dirs = context.getExternalMediaDirs();
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "media-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    // Also create named SD card and OTG symlinks
                    createRemovableStorageSymlinks(context, storageDir, LOG_TAG);

                    Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
                    TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                        "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                        true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                }
            }
        }.start();
    }

    /**
     * Setup dedicated SD card symlinks: ~/storage/sdcard, ~/storage/sdcard-1, etc.
     * Supports Android 8 (API 26) through Android 15 (API 35).
     * Run this via the termux-setup-sdcard command.
     */
    static void setupSdCardSymlinks(final Context context) {
        final String LOG_TAG = "termux-setup-sdcard";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup SD Card Error";

        Logger.logInfo(LOG_TAG, "Setting up SD card symlinks.");

        new Thread() {
            public void run() {
                try {
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;
                    if (!storageDir.exists()) {
                        storageDir.mkdirs();
                    }

                    List<RemovableVolume> volumes = getRemovableStorageVolumes(context);
                    int sdcardIndex = 0;
                    int otgIndex = 0;
                    boolean foundAny = false;

                    for (RemovableVolume vol : volumes) {
                        if (vol.path == null || vol.path.isEmpty()) continue;
                        File volumeDir = new File(vol.path);
                        if (!volumeDir.exists() || !volumeDir.canRead()) continue;

                        foundAny = true;
                        String symlinkName;
                        if (vol.isOtg) {
                            symlinkName = (otgIndex == 0) ? "otg" : "otg-" + otgIndex;
                            otgIndex++;
                        } else {
                            symlinkName = (sdcardIndex == 0) ? "sdcard" : "sdcard-" + sdcardIndex;
                            sdcardIndex++;
                        }

                        File symlinkFile = new File(storageDir, symlinkName);
                        // Remove stale symlink if exists
                        if (symlinkFile.exists() || android.system.OsConstants.S_ISLNK(
                                (int) Os.lstat(symlinkFile.getAbsolutePath()).st_mode)) {
                            symlinkFile.delete();
                        }
                        Logger.logInfo(LOG_TAG, "Creating symlink ~/storage/" + symlinkName + " -> " + vol.path + " (" + vol.description + ")");
                        Os.symlink(vol.path, symlinkFile.getAbsolutePath());
                    }

                    if (!foundAny) {
                        Logger.logInfo(LOG_TAG, "No removable SD card or OTG storage detected.");
                        android.widget.Toast.makeText(context,
                            "No SD card or OTG storage detected. Insert SD card or connect OTG device first.",
                            android.widget.Toast.LENGTH_LONG).show();
                    } else {
                        Logger.logInfo(LOG_TAG, "SD card/OTG symlinks created successfully. Found "
                            + sdcardIndex + " SD card(s) and " + otgIndex + " OTG device(s).");
                        android.widget.Toast.makeText(context,
                            "SD card/OTG symlinks created: " + sdcardIndex + " SD card(s), " + otgIndex + " OTG device(s).",
                            android.widget.Toast.LENGTH_LONG).show();
                    }

                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup SD Card Error: Error setting up link", e);
                    TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                        "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                        true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                }
            }
        }.start();
    }

    /**
     * Called internally during setupStorageSymlinks to also add named sdcard/otg symlinks.
     */
    private static void createRemovableStorageSymlinks(Context context, File storageDir, String LOG_TAG) {
        try {
            List<RemovableVolume> volumes = getRemovableStorageVolumes(context);
            int sdcardIndex = 0;
            int otgIndex = 0;

            for (RemovableVolume vol : volumes) {
                if (vol.path == null || vol.path.isEmpty()) continue;
                File volumeDir = new File(vol.path);
                if (!volumeDir.exists()) continue;

                String symlinkName;
                if (vol.isOtg) {
                    symlinkName = (otgIndex == 0) ? "otg" : "otg-" + otgIndex;
                    otgIndex++;
                } else {
                    symlinkName = (sdcardIndex == 0) ? "sdcard" : "sdcard-" + sdcardIndex;
                    sdcardIndex++;
                }

                File symlinkFile = new File(storageDir, symlinkName);
                Logger.logInfo(LOG_TAG, "Setting up removable storage symlink ~/storage/" + symlinkName + " -> " + vol.path);
                Os.symlink(vol.path, symlinkFile.getAbsolutePath());
            }
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Error creating removable storage symlinks", e);
        }
    }

    /**
     * Holds info about a removable storage volume (SD card or OTG/USB).
     */
    static class RemovableVolume {
        String path;
        String description;
        boolean isOtg;

        RemovableVolume(String path, String description, boolean isOtg) {
            this.path = path;
            this.description = description;
            this.isOtg = isOtg;
        }
    }

    /**
     * Detect removable storage volumes (SD cards and OTG/USB drives) across Android 8–15.
     *
     * Strategy:
     *  1. Use StorageManager.getStorageVolumes() (API 24+) for best info.
     *  2. Fall back to parsing getExternalFilesDirs() for older/restricted cases.
     *  3. Use StorageVolume path via getDirectory() (API 30+) or reflection for API 26-29.
     *  4. Distinguish OTG by description ("usb", "otg") or path keywords.
     */
    static List<RemovableVolume> getRemovableStorageVolumes(Context context) {
        List<RemovableVolume> result = new java.util.ArrayList<>();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Use StorageManager for API 24+ (Android 7+), covers all our targets
            StorageManager sm = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                List<StorageVolume> volumes = sm.getStorageVolumes();
                for (StorageVolume vol : volumes) {
                    // Skip primary (non-removable) storage
                    if (!vol.isRemovable()) continue;

                    String path = getStorageVolumePath(vol);
                    if (path == null || path.isEmpty()) continue;

                    // Check mounted state
                    String state = vol.getState();
                    if (!Environment.MEDIA_MOUNTED.equals(state) &&
                        !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) continue;

                    String description = vol.getDescription(context);
                    boolean isOtg = isOtgVolume(vol, path, description);

                    result.add(new RemovableVolume(path, description, isOtg));
                }
            }
        }

        // Fallback: if StorageManager gave nothing, use getExternalFilesDirs
        if (result.isEmpty()) {
            result = getRemovableStorageViaExternalDirs(context);
        }

        return result;
    }

    /**
     * Get the filesystem path from a StorageVolume, supporting Android 8-15.
     * - Android 11+ (API 30): Use getDirectory()
     * - Android 8-10 (API 26-29): Use reflection on getPath() or getPathFile()
     */
    private static String getStorageVolumePath(StorageVolume vol) {
        // Android 11+: public API
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            java.io.File dir = vol.getDirectory();
            if (dir != null) return dir.getAbsolutePath();
        }

        // Android 8-10: use reflection to get hidden getPath() method
        try {
            Method getPath = StorageVolume.class.getDeclaredMethod("getPath");
            getPath.setAccessible(true);
            Object pathObj = getPath.invoke(vol);
            if (pathObj instanceof String) return (String) pathObj;
        } catch (Exception e) {
            // try getPathFile
        }

        try {
            Method getPathFile = StorageVolume.class.getDeclaredMethod("getPathFile");
            getPathFile.setAccessible(true);
            Object fileObj = getPathFile.invoke(vol);
            if (fileObj instanceof java.io.File) return ((java.io.File) fileObj).getAbsolutePath();
        } catch (Exception ignored) {}

        // Last resort: try to parse from toString()
        try {
            String str = vol.toString();
            // StorageVolume.toString() often contains "path=/storage/XXXX-XXXX"
            int pathIdx = str.indexOf("path=");
            if (pathIdx >= 0) {
                int end = str.indexOf(',', pathIdx);
                if (end < 0) end = str.indexOf('}', pathIdx);
                if (end < 0) end = str.length();
                return str.substring(pathIdx + 5, end).trim();
            }
        } catch (Exception ignored) {}

        return null;
    }

    /**
     * Detect if a storage volume is OTG/USB by checking description and path.
     * Works for Android 8-15: no official "isUsb" API exists until workarounds.
     */
    private static boolean isOtgVolume(StorageVolume vol, String path, String description) {
        if (description != null) {
            String descLower = description.toLowerCase();
            if (descLower.contains("usb") || descLower.contains("otg")) return true;
        }
        if (path != null) {
            String pathLower = path.toLowerCase();
            // OTG paths often contain "usb" or "usbotg" or mount under /mnt/media_rw/
            if (pathLower.contains("usb") || pathLower.contains("otg")) return true;
        }
        return false;
    }

    /**
     * Fallback detection: scan getExternalFilesDirs() for removable storage.
     * Index 0 = primary (skip), index 1+ = SD card or OTG.
     * Works on all Android versions including 8.
     */
    private static List<RemovableVolume> getRemovableStorageViaExternalDirs(Context context) {
        List<RemovableVolume> result = new java.util.ArrayList<>();
        File[] externalDirs = context.getExternalFilesDirs(null);
        if (externalDirs == null) return result;

        // Primary storage path for comparison
        String primaryPath = Environment.getExternalStorageDirectory().getAbsolutePath();

        for (int i = 0; i < externalDirs.length; i++) {
            File dir = externalDirs[i];
            if (dir == null) continue;

            // Check if this is mounted
            String state = Environment.getExternalStorageState(dir);
            if (!Environment.MEDIA_MOUNTED.equals(state) &&
                !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) continue;

            // Get the root of this external volume (strip the Android/data/... suffix)
            String volumeRoot = getVolumeRootFromExternalDir(dir.getAbsolutePath());
            if (volumeRoot == null) continue;

            // Skip primary storage
            if (volumeRoot.startsWith(primaryPath)) continue;

            boolean isOtg = volumeRoot.toLowerCase().contains("usb") ||
                             volumeRoot.toLowerCase().contains("otg");
            String description = isOtg ? "USB OTG Storage" : "SD Card";

            result.add(new RemovableVolume(volumeRoot, description, isOtg));
        }
        return result;
    }

    /**
     * Strip the Android/data/com.termux path suffix to get the volume root.
     * E.g. "/storage/XXXX-XXXX/Android/data/com.termux/files" -> "/storage/XXXX-XXXX"
     */
    private static String getVolumeRootFromExternalDir(String dirPath) {
        // Walk up from the given path to find the volume root
        // Volume roots are typically at depth /storage/XXXX or /mnt/media_rw/XXXX
        String[] androidDataMarkers = {"/Android/data/", "/Android/obb/"};
        for (String marker : androidDataMarkers) {
            int idx = dirPath.indexOf(marker);
            if (idx >= 0) {
                return dirPath.substring(0, idx);
            }
        }
        // If we can't find the marker, return the path itself trimmed to 2 levels after root
        // e.g. /storage/XXXX-XXXX/...  -> take /storage/XXXX-XXXX
        java.io.File file = new java.io.File(dirPath);
        // Walk up to find the storage root (2 components after /)
        java.io.File parent = file;
        while (parent != null) {
            java.io.File grandParent = parent.getParentFile();
            if (grandParent != null && grandParent.getParentFile() != null &&
                grandParent.getParentFile().getAbsolutePath().equals("/")) {
                // parent is at /storage/XXXX level
                return parent.getAbsolutePath();
            }
            parent = grandParent;
        }
        return dirPath;
    }

    private static Error ensureDirectoryExists(File directory) {
        return FileUtils.createDirectoryFile(directory.getAbsolutePath());
    }

    public static byte[] loadZipBytes() {
        // Only load the shared library when necessary to save memory usage.
        System.loadLibrary("termux-bootstrap");
        return getZip();
    }

    public static native byte[] getZip();

}
