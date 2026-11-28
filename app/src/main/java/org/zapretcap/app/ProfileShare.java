package org.zapretcap.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ProfileShare extends FileProvider {
    static final String RECIPIENT = "zapretcapsupport@gmail.com";

    static void compose(Activity activity, String name) {
        File file = Data.generatedFile(activity, name);
        if (file == null || !file.isFile()) {
            Toast.makeText(activity, R.string.profile_share_missing, Toast.LENGTH_LONG).show();
            return;
        }

        String label = Data.strategyLabel(activity, name);
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".profiles",
                file, label + Data.EXT_VPN);
        Intent email = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_EMAIL, new String[]{RECIPIENT})
                .putExtra(Intent.EXTRA_SUBJECT, activity.getString(R.string.profile_mail_subject, label))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        email.setClipData(ClipData.newRawUri(label, uri));

        PackageManager manager = activity.getPackageManager();
        List<ResolveInfo> mailClients = manager.queryIntentActivities(
                new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")), PackageManager.MATCH_DEFAULT_ONLY);
        Map<String, CharSequence> choices = new LinkedHashMap<>();
        for (ResolveInfo client : mailClients) {
            String packageName = client.activityInfo.packageName;
            Intent forClient = new Intent(email).setPackage(packageName);
            if (forClient.resolveActivity(manager) != null) {
                choices.putIfAbsent(packageName, client.loadLabel(manager));
            }
        }
        String[] packages = choices.keySet().toArray(new String[0]);
        if (packages.length == 0) {
            Toast.makeText(activity, R.string.profile_mail_unavailable, Toast.LENGTH_LONG).show();
        } else if (packages.length == 1) {
            open(activity, email, packages[0]);
        } else {
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.profile_mail_client)
                    .setItems(choices.values().toArray(new CharSequence[0]),
                            (dialog, index) -> open(activity, email, packages[index]))
                    .show();
        }
    }

    private static void open(Activity activity, Intent email, String packageName) {
        try {
            activity.startActivity(new Intent(email).setPackage(packageName));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(activity, R.string.profile_mail_unavailable, Toast.LENGTH_LONG).show();
        }
    }
}
