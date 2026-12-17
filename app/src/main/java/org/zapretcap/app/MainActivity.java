package org.zapretcap.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.zapretcap.tgproxy.Stats;
import org.zapretcap.tgproxy.TgWsProxy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Главный экран: включить, выключить и выбрать конфиг отдельно для Wi-Fi и мобильной сети. */
public class MainActivity extends Activity implements AppState.Listener {
    private static final int REQUEST_VPN = 1;
    private static final int REQUEST_PLAYBACK_VPN = 5;
    private static final int REQUEST_PROFILE_IMPORT = 6;
    private static final int REQUEST_PROFILE_EXPORT = 7;
    private static final String PENDING_EXPORT = "pending_profile_export";

    private final List<String> names = new ArrayList<>();

    private SharedPreferences prefs;
    private TextView status;
    private TextView error;
    private TextView hint;
    private View wifiNameAccess;
    private static final int REQUEST_LOCATION = 3;
    private static final int REQUEST_BACKGROUND_LOCATION = 4;
    private Button toggle;
    private View bgCard;
    private TextView bgText;
    private List<String> editingScopes = java.util.Collections.singletonList(NetKind.WIFI);
    private android.widget.LinearLayout bgButtons;
    private ListView list;
    private ConfigAdapter adapter;
    private View hero;
    private ImageView heroIcon;
    private TextView statusDetail;
    private TextView tabWifi;
    private TextView tabCell;
    /** Для какой сети сейчас открыт выбор конфига. */
    private String editingKind;
    private String lastKind;
    private TextView tgStatus;
    private TextView tgStrategy;
    private AlertDialog tgProfileDialog;
    private String pendingExport;
    private TextView updateButton;
    private boolean updateChecking;
    /** Обновление, которое ждёт разрешения на установку: после возврата из настроек оно продолжится само. */
    private UpdateChecker.Release pendingUpdate;
    private Switch tgSwitch;
    private View testButton;
    private AlertDialog testDialog;
    private AlertDialog freezeChoiceDialog;
    private AlertDialog partialChoiceDialog;
    private AlertDialog saveProfileDialog;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable testTick = this::updateTest;
    private YoutubePlaybackRequest displayingPlayback;
    private AlertDialog playbackChoiceDialog;
    private final Runnable statsTick = new Runnable() {
        @Override
        public void run() {
            refreshNetworkUi();
            updateTelegram();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashLog.install(this);
        setContentView(R.layout.activity_main);
        SystemBars.apply(this);
        prefs = BypassVpnService.prefs(this);
        pendingExport = savedInstanceState == null ? null : savedInstanceState.getString(PENDING_EXPORT);

        list = findViewById(R.id.list);
        LayoutInflater inflater = getLayoutInflater();
        View header = inflater.inflate(R.layout.main_header, list, false);
        View footer = inflater.inflate(R.layout.main_footer, list, false);
        list.addHeaderView(header, null, false);
        list.addFooterView(footer, null, false);

        status = header.findViewById(R.id.status);
        statusDetail = header.findViewById(R.id.status_detail);
        error = header.findViewById(R.id.error);
        hint = header.findViewById(R.id.hint);
        wifiNameAccess = header.findViewById(R.id.wifi_name_access);
        wifiNameAccess.setOnClickListener(v -> requestWifiName());
        hero = header.findViewById(R.id.hero);
        heroIcon = header.findViewById(R.id.hero_icon);
        toggle = header.findViewById(R.id.toggle);
        bgCard = header.findViewById(R.id.bg_card);
        bgText = header.findViewById(R.id.bg_text);
        bgButtons = header.findViewById(R.id.bg_buttons);
        footer.findViewById(R.id.open_bypass_settings).setOnClickListener(
                v -> startActivity(new Intent(this, BypassSettingsActivity.class)));
        updateButton = footer.findViewById(R.id.check_update);
        updateButton.setOnClickListener(v -> checkUpdate(true));
        showUpdateState();
        header.findViewById(R.id.profile_import).setOnClickListener(v -> openProfileImport());
        header.findViewById(R.id.profile_export).setOnClickListener(v -> pickProfileToExport());
        tabWifi = header.findViewById(R.id.tab_wifi);
        tabCell = header.findViewById(R.id.tab_cell);
        tabWifi.setOnClickListener(v -> showKind(NetKind.WIFI));
        tabCell.setOnClickListener(v -> showKind(NetKind.CELL));

        adapter = new ConfigAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index >= 0 && index < names.size()) {
                onStrategyPicked(names.get(index));
            }
        });

        list.setOnItemLongClickListener((parent, view, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index < 0 || index >= names.size() || Data.generatedFile(this, names.get(index)) == null) {
                return false;
            }
            showProfileActions(names.get(index));
            return true;
        });

        toggle.setOnClickListener(v -> onToggle());
        testButton = header.findViewById(R.id.test_configs);
        testButton.setOnClickListener(v -> showTestSelection());
        header.findViewById(R.id.open_domains).setOnClickListener(
                v -> startActivity(new Intent(this, DomainListActivity.class)));

        editingKind = NetKind.current(this);

        tgStatus = header.findViewById(R.id.tg_status);
        tgSwitch = header.findViewById(R.id.tg_switch);
        tgSwitch.setOnClickListener(v -> {
            if (tgSwitch.isChecked()) {
                TelegramProxyService.start(this);
                askBatteryExemption();
            } else {
                TelegramProxyService.stop(this);
            }
        });
        header.findViewById(R.id.tg_connect).setOnClickListener(v -> connectTelegram());
        header.findViewById(R.id.tg_profile_test).setOnClickListener(v -> pickWorkingTgProfile());
        tgStrategy = header.findViewById(R.id.tg_strategy_pick);
        tgStrategy.setOnClickListener(v -> pickTgStrategy());
        header.findViewById(R.id.tg_open_settings).setOnClickListener(
                v -> startActivity(new Intent(this, TgProxySettingsActivity.class)));

        refreshNetworkUi();
        loadStrategies();
        requestNotifications();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(PENDING_EXPORT, pendingExport);
    }

    @Override
    protected void onStart() {
        super.onStart();
        AppState.setListener(this);
        if (pendingUpdate != null) {
            UpdateChecker.Release release = pendingUpdate;
            pendingUpdate = null;
            if (UpdateInstaller.canInstall(this)) {
                installUpdate(release);
            }
        }
        if (UpdateChecker.due(this)) {
            checkUpdate(false);
        } else {
            showUpdateState();
        }
        refreshNetworkUi();
        // работающий движок читает списки и настройки только при запуске
        boolean listsChanged = UserLists.consumeChanged();
        boolean settingsChanged = BypassSettings.consumeChanged();
        if ((listsChanged || settingsChanged) && AppState.phase == AppState.Phase.ON) {
            start();
            Toast.makeText(this, R.string.domains_applied, Toast.LENGTH_SHORT).show();
        }
        // человек мог вернуться из настроек: проверяем заново и убираем уведомление, если всё исправлено
        updateBackground();
        onStateChanged();
        statsTick.run();
        updateTest();
        // служба могла быть остановлена системой, пока приложения не было на экране
        if (TgProxySettings.prefs(this).getBoolean(TgProxySettings.ENABLED, false)) {
            if (AppState.tgPhase == AppState.Phase.OFF) {
                TelegramProxyService.start(this);
            }
            askBatteryExemption();
        }
    }

    @Override
    protected void onPause() {
        if (displayingPlayback != null && displayingPlayback.launched) {
            displayingPlayback.leftApp = true;
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(statsTick);
        handler.removeCallbacks(testTick);
        if (tgProfileDialog != null) {
            tgProfileDialog.dismiss();
        }
        closeTestDialog();
        if (freezeChoiceDialog != null) {
            freezeChoiceDialog.dismiss();
        }
        if (partialChoiceDialog != null) {
            partialChoiceDialog.dismiss();
        }
        if (saveProfileDialog != null) {
            saveProfileDialog.dismiss();
        }
        if (playbackChoiceDialog != null) {
            playbackChoiceDialog.dismiss();
        }
        AppState.setListener(null);
        super.onStop();
    }

    private String selected() {
        return Data.strategyFor(this, editingKind, editingScopes);
    }

    private void refreshNetworkUi() {
        String current = NetKind.current(this);
        boolean changed = !current.equals(lastKind);
        String kind = changed ? current : editingKind;
        NetKind.WifiId wifi = NetKind.WIFI.equals(current) ? NetKind.wifiId(this) : null;
        List<String> scopes = NetKind.scopes(kind, wifi);
        if (changed || !scopes.equals(editingScopes)) {
            showKind(kind, current, scopes);
        }
        updateWifiHint(wifi);
    }

    /** Показать выбор конфига для сети. Сеть, в которой телефон сейчас, отмечена в названии вкладки. */
    private void showKind(String kind) {
        String current = NetKind.current(this);
        NetKind.WifiId wifi = NetKind.WIFI.equals(current) ? NetKind.wifiId(this) : null;
        showKind(kind, current, NetKind.scopes(kind, wifi));
        updateWifiHint(wifi);
    }

    private void showKind(String kind, String current, List<String> scopes) {
        if (!current.equals(lastKind) && AppState.phase == AppState.Phase.ON) {
            showActiveNetwork(current);
        }
        lastKind = current;
        editingKind = kind;
        editingScopes = scopes;
        sortConfigs();
        tabWifi.setSelected(NetKind.WIFI.equals(kind));
        tabCell.setSelected(NetKind.CELL.equals(kind));
        tabWifi.setText(NetKind.WIFI.equals(current)
                ? getString(R.string.net_current_suffix, getString(R.string.net_wifi)) : getString(R.string.net_wifi));
        tabCell.setText(NetKind.CELL.equals(current)
                ? getString(R.string.net_current_suffix, getString(R.string.net_cell)) : getString(R.string.net_cell));
        adapter.notifyDataSetChanged();
    }

    private void sortConfigs() {
        sortProfileChoices(names, selected(), Data.recommended(editingKind));
    }

    private void sortProfileChoices(List<String> profiles, String chosen, String recommended) {
        Map<String, String> customTitles = new HashMap<>();
        for (String name : profiles) {
            if (Data.generatedFile(this, name) != null) {
                customTitles.put(name, Data.strategyLabel(this, name));
            }
        }
        profiles.sort(Comparator.comparing((String name) -> !customTitles.containsKey(name))
                .thenComparing(name -> !name.equals(chosen))
                .thenComparing(name -> !name.equals(recommended))
                .thenComparing(name -> customTitles.getOrDefault(name, name), Data::compareNatural)
                .thenComparing(Comparator.naturalOrder()));
    }

    private void loadStrategies() {
        names.clear();
        try {
            names.addAll(Data.strategies(this));
        } catch (IOException e) {
            AppState.set(AppState.Phase.OFF, null, e.getMessage());
        }
        if (!names.contains(selected()) && !names.isEmpty()) {
            // такого конфига больше нет, например после обновления приложения
            Data.setStrategyFor(this, editingKind, names.get(0));
        }
        sortConfigs();
        adapter.notifyDataSetChanged();
    }

    private void showActiveNetwork(String kind) {
        statusDetail.setText(getString(R.string.status_detail_on, Data.strategyLabel(this, AppState.strategy),
                getString(NetKind.CELL.equals(kind) ? R.string.net_cell : R.string.net_wifi)));
    }

    @Override
    public void onStateChanged() {
        AppState.Phase phase = AppState.phase;
        boolean on = phase == AppState.Phase.ON;
        if (on) {
            status.setText(R.string.status_on_short);
            showActiveNetwork(NetKind.current(this));
            toggle.setText(R.string.turn_off);
        } else if (phase == AppState.Phase.STARTING) {
            status.setText(R.string.status_starting);
            statusDetail.setText(Data.strategyLabel(this, AppState.strategy));
            toggle.setText(R.string.turn_off);
        } else {
            status.setText(R.string.status_off_short);
            statusDetail.setText(R.string.status_detail_off);
            toggle.setText(R.string.turn_on);
        }
        hero.setBackgroundResource(on ? R.drawable.bg_card_on : R.drawable.bg_card);
        int accent = getColor(R.color.accent);
        int muted = getColor(R.color.muted);
        heroIcon.setImageTintList(android.content.res.ColorStateList.valueOf(on ? getColor(R.color.on_accent) : muted));
        heroIcon.setBackgroundTintList(android.content.res.ColorStateList.valueOf(on ? accent : getColor(R.color.surface_alt)));
        // основное действие выделено, когда обход выключен: выключение не должно быть самым заметным на экране
        toggle.setBackgroundTintList(android.content.res.ColorStateList.valueOf(on ? getColor(R.color.surface) : accent));
        toggle.setTextColor(on ? getColor(R.color.on_surface) : getColor(R.color.on_accent));
        String message = AppState.error;
        error.setText(message);
        error.setVisibility(message == null || message.isEmpty() ? View.GONE : View.VISIBLE);
        updateTelegram();
    }

    private void showUpdateState() {
        if (updateChecking) {
            updateButton.setText(R.string.update_checking);
            return;
        }
        String update = UpdateChecker.knownUpdate(this);
        updateButton.setText(update != null
                ? getString(R.string.update_available_button, update)
                : getString(R.string.update_check, UpdateChecker.installedVersion(this)));
        updateButton.setTextColor(getColor(update != null ? R.color.accent : R.color.on_surface));
    }

    /** По кнопке показываем результат; сама проверка раз в сутки только меняет надпись на кнопке. */
    private void checkUpdate(boolean manual) {
        if (updateChecking) {
            return;
        }
        updateChecking = true;
        showUpdateState();
        new Thread(() -> {
            UpdateChecker.Release release = null;
            String failure = null;
            try {
                release = UpdateChecker.fetch(this);
            } catch (IOException e) {
                failure = String.valueOf(e.getMessage());
            }
            UpdateChecker.Release result = release;
            String error = failure;
            runOnUiThread(() -> {
                updateChecking = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                showUpdateState();
                if (manual) {
                    showUpdateResult(result, error);
                }
            });
        }, "update-check").start();
    }

    private void showUpdateResult(UpdateChecker.Release release, String error) {
        String installed = UpdateChecker.installedVersion(this);
        if (release == null) {
            Toast.makeText(this, getString(R.string.update_failed, error), Toast.LENGTH_LONG).show();
            return;
        }
        if (!UpdateChecker.isNewer(release.version, installed)) {
            Toast.makeText(this, getString(R.string.update_latest, installed), Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.update_available_title, release.version))
                .setMessage(getString(R.string.update_available_message, installed,
                        UpdateChecker.plainNotes(release.notes)))
                .setPositiveButton(R.string.update_install, (d, w) -> installUpdate(release))
                .setNeutralButton(R.string.update_open, (d, w) -> openUrl(release.pageUrl))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void installUpdate(UpdateChecker.Release release) {
        if (!UpdateInstaller.canInstall(this)) {
            // уведомление на многих прошивках обрезает длинный текст, поэтому объясняем в окне
            new AlertDialog.Builder(this)
                    .setTitle(R.string.update_permission_title)
                    .setMessage(R.string.update_need_permission)
                    .setPositiveButton(R.string.update_permission_open, (d, w) -> {
                        pendingUpdate = release;
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (ActivityNotFoundException e) {
                            pendingUpdate = null;
                            openUrl(release.pageUrl);
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        android.widget.ProgressBar bar = new android.widget.ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad / 2, pad, 0);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.update_downloading, release.version))
                // строка сообщения нужна сразу: появиться позже она не сможет
                .setMessage("")
                .setView(bar)
                .setCancelable(false)
                .show();
        new Thread(() -> {
            String failure = null;
            java.io.File apk = null;
            try {
                apk = UpdateInstaller.download(this, release.apkUrl, (done, total) -> runOnUiThread(() -> {
                    if (total > 0) {
                        bar.setIndeterminate(false);
                        bar.setMax((int) (total / 1024));
                        bar.setProgress((int) (done / 1024));
                        dialog.setMessage(getString(R.string.update_progress,
                                Stats.humanBytes(done), Stats.humanBytes(total)));
                    }
                }));
                UpdateInstaller.install(this, apk);
            } catch (IOException | RuntimeException e) {
                failure = String.valueOf(e.getMessage());
            }
            String error = failure;
            runOnUiThread(() -> {
                if (!isDestroyed()) {
                    dialog.dismiss();
                }
                if (error != null) {
                    Toast.makeText(this, getString(R.string.update_download_failed, error), Toast.LENGTH_LONG).show();
                }
            });
        }, "update-download").start();
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText(url, url));
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    /** Конфиг прокси выбирается отдельно от основного обхода: с некоторыми конфигами YouTube работает, а Telegram нет. */
    private void pickTgStrategy() {
        java.util.List<String> names = TgProxySettings.strategyChoices(this);
        sortProfileChoices(names.subList(1, names.size()), TgProxySettings.strategy(this), null);
        String[] labels = new String[names.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = TgProxySettings.strategyLabel(this, names.get(i));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.tg_section_strategy)
                .setSingleChoiceItems(labels, Math.max(names.indexOf(TgProxySettings.strategy(this)), 0), (choice, which) -> {
                    TgProxySettings.setStrategy(this, names.get(which));
                    choice.dismiss();
                    updateTelegram();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        dialog.getListView().setOnItemLongClickListener((parent, view, position, id) -> {
            String name = names.get(position);
            if (Data.generatedFile(this, name) == null) {
                return false;
            }
            dialog.dismiss();
            showProfileActions(name);
            return true;
        });
    }

    private void pickWorkingTgProfile() {
        String initial = TgProxySettings.strategy(this);
        List<String> candidates = TgProxySettings.strategyChoices(this);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.tg_profile_test)
                .setMessage(getString(R.string.tg_profile_start, TgProxySettings.strategyLabel(this, initial)))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setCanceledOnTouchOutside(false);
        TgProfileTest test = new TgProfileTest(this, TgProxySettings.load(this), message ->
                runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        dialog.setMessage(message);
                    }
                }));
        Thread worker = new Thread(() -> {
            try {
                TgProfileTest.Match match = test.search(initial, candidates);
                runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                        showTgProfileResult(initial, match);
                    }
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        dialog.setMessage(getString(R.string.tg_profile_error,
                                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText(android.R.string.ok);
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "tg-profile-test");
        dialog.setOnDismissListener(ignored -> {
            worker.interrupt();
            test.cancel();
            if (tgProfileDialog == dialog) {
                tgProfileDialog = null;
            }
        });
        tgProfileDialog = dialog;
        dialog.show();
        worker.start();
    }

    private void showTgProfileResult(String initial, TgProfileTest.Match match) {
        AlertDialog.Builder result = new AlertDialog.Builder(this).setTitle(R.string.tg_profile_test);
        if (match == null) {
            result.setMessage(R.string.tg_profile_none).setPositiveButton(android.R.string.ok, null);
        } else {
            String label = match.name == null ? getString(R.string.tg_profile_generated)
                    : TgProxySettings.strategyLabel(this, match.name);
            result.setMessage(getString(R.string.tg_profile_found, label, match.checks)
                    + "\n\n" + getString(R.string.tg_profile_media_note));
            if (initial.equals(match.name)) {
                result.setPositiveButton(android.R.string.ok, null);
            } else {
                result.setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.tg_profile_select, (dialog, which) -> {
                            try {
                                String profile = match.name == null
                                        ? Data.saveTelegramProfile(this, label, match.generatedRules) : match.name;
                                TgProxySettings.setStrategy(this, profile);
                                updateTelegram();
                            } catch (IOException e) {
                                Toast.makeText(this, getString(R.string.tg_profile_error, e.getMessage()),
                                        Toast.LENGTH_LONG).show();
                            }
                        });
            }
        }
        result.show().setCanceledOnTouchOutside(false);
    }

    private void updateTelegram() {
        tgStrategy.setText(getString(R.string.tg_strategy_pick,
                TgProxySettings.strategyLabel(this, TgProxySettings.strategy(this))));
        AppState.Phase phase = AppState.tgPhase;
        TgWsProxy proxy = AppState.tgProxy;
        tgSwitch.setChecked(phase != AppState.Phase.OFF);
        if (phase == AppState.Phase.ON && proxy != null && proxy.stats().recentBadKey()) {
            tgStatus.setText(R.string.tg_status_bad_key);
        } else if (phase == AppState.Phase.ON && proxy != null) {
            Stats stats = proxy.stats();
            tgStatus.setText(getString(R.string.tg_status_on, (int) stats.active(),
                    Stats.humanBytes(stats.bytesDown()), Stats.humanBytes(stats.bytesUp())));
        } else if (phase == AppState.Phase.STARTING) {
            tgStatus.setText(R.string.tg_status_starting);
        } else {
            String message = AppState.tgError;
            tgStatus.setText(message != null ? message : getString(R.string.tg_status_off));
        }
    }

    /**
     * Экономия батареи на многих телефонах усыпляет приложение даже со службой, и прокси перестаёт отвечать,
     * а Telegram переподключается по кругу. Спрашиваем один раз: решение за человеком, и система покажет свой запрос.
     */
    private void askBatteryExemption() {
        if (prefs.getBoolean("battery_asked", false)) {
            return;
        }
        prefs.edit().putBoolean("battery_asked", true).apply();
        if (getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName())) {
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            // у производителя нет такого экрана: остаётся настройка вручную, она описана в README
        }
    }

    /** Telegram сам спросит, добавить ли прокси: нужна только ссылка, а прокси к этому моменту должен работать. */
    private void connectTelegram() {
        if (AppState.tgPhase == AppState.Phase.OFF) {
            TelegramProxyService.start(this);
        }
        String link = TgProxySettings.load(this).link();
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)));
        } catch (ActivityNotFoundException e) {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("tg proxy", link));
            Toast.makeText(this, R.string.tg_no_telegram, Toast.LENGTH_LONG).show();
        }
    }

    private void showTestSelection() {
        if (ConfigTester.pending() != null) {
            updateTest();
            return;
        }
        List<Map.Entry<String, List<String>>> websites;
        try {
            websites = new ArrayList<>(ConfigTester.websiteChoices(this).entrySet());
        } catch (IOException e) {
            Toast.makeText(this, getString(R.string.test_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.test_select_youtube));
        labels.add(getString(R.string.test_select_discord));
        labels.add(getString(R.string.test_select_music));
        int firstWebsite = labels.size();
        for (Map.Entry<String, List<String>> site : websites) {
            labels.add(site.getKey());
        }
        int freezeOption = labels.size();
        labels.add(getString(R.string.test_select_freeze));
        boolean[] checked = new boolean[labels.size()];
        java.util.Arrays.fill(checked, 0, firstWebsite, true);
        for (int index = firstWebsite; index < freezeOption; index++) {
            String site = labels.get(index);
            checked[index] = !site.equals("Chess.com") && !site.equals("Facebook");
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.test_select_title)
                .setMultiChoiceItems(labels.toArray(new String[0]), checked, (dialog, index, enabled) -> {
                    checked[index] = enabled;
                    boolean any = false;
                    for (boolean value : checked) {
                        any |= value;
                    }
                    ((AlertDialog) dialog).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(any);
                })
                .setPositiveButton(R.string.test_button, (dialog, which) -> {
                    List<String> selected = new ArrayList<>();
                    for (int index = 0; index < websites.size(); index++) {
                        if (checked[index + firstWebsite]) {
                            selected.addAll(websites.get(index).getValue());
                        }
                    }
                    startTest(new ConfigTester.Selection(checked[0], checked[2], checked[1],
                            checked[freezeOption], selected));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show().setCanceledOnTouchOutside(false);
    }

    private void startTest(ConfigTester.Selection selection) {
        if (selection.youtube && YoutubePlaybackRequest.findPlayers(getPackageManager()).vpnPackages().isEmpty()) {
            Toast.makeText(this, R.string.test_youtube_app_missing, Toast.LENGTH_LONG).show();
            return;
        }
        ConfigTester.start(this, selection);
        updateTest();
    }

    private void updateTest() {
        YoutubePlaybackRequest request = ConfigTester.playbackRequest();
        if (request != null) {
            if (testDialog != null) {
                closeTestDialog();
            }
            updatePlayback(request);
            handler.removeCallbacks(testTick);
            handler.postDelayed(testTick, 500);
            return;
        }
        closePlayback();
        ConfigTester test = ConfigTester.pending();
        if (test == null) {
            closeTestDialog();
            return;
        }
        if (test.finished()) {
            closeTestDialog();
            if (partialChoiceDialog != null) {
                partialChoiceDialog.dismiss();
            }
            if (test.hasDraft()) {
                if (saveProfileDialog == null) {
                    showSaveProfile(test);
                }
            } else {
                test.markShown();
                showTestResults(test);
            }
            return;
        }
        if (test.awaitingPartialChoice()) {
            closeTestDialog();
            handler.removeCallbacks(testTick);
            if (partialChoiceDialog == null) {
                showPartialChoice(test);
            }
            return;
        }
        if (test.awaitingFreezeChoice()) {
            closeTestDialog();
            handler.removeCallbacks(testTick);
            if (freezeChoiceDialog == null) {
                showFreezeChoice(test);
            }
            return;
        }
        if (testDialog == null) {
            testDialog = new AlertDialog.Builder(this)
                    .setTitle(R.string.test_title)
                    .setMessage(test.progress())
                    .setCancelable(false)
                    .setPositiveButton(R.string.test_save_and_skip, null)
                    .setNegativeButton(android.R.string.cancel, (dialog, which) -> test.cancel())
                    .show();
            testDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                test.requestSaveAndSkip();
                updateTest();
            });
            // проверка идёт несколько минут, а уснувший телефон исказил бы результат
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            testDialog.setMessage(test.progress());
        }
        testDialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(test.canSaveAndSkip());
        testDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(!test.partial() || test.checkingPartial());
        handler.removeCallbacks(testTick);
        handler.postDelayed(testTick, 500);
    }

    private void showFreezeChoice(ConfigTester test) {
        List<CharSequence> options = new ArrayList<>();
        options.add(getString(R.string.test_freeze_continue));
        options.add(getString(R.string.test_freeze_skip));
        if (test.canSaveAndSkip()) {
            options.add(getString(R.string.test_save_and_skip));
        }
        freezeChoiceDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.test_freeze_choice)
                .setItems(options.toArray(new CharSequence[0]), (dialog, index) -> {
                    if (index == 2) {
                        test.requestSaveAndSkip();
                    } else {
                        test.chooseFreezeSearch(index == 0);
                    }
                    handler.post(testTick);
                })
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> {
                    test.cancel();
                    handler.post(testTick);
                })
                .setCancelable(false)
                .show();
        freezeChoiceDialog.setOnDismissListener(ignored -> freezeChoiceDialog = null);
    }

    private void showPartialChoice(ConfigTester test) {
        partialChoiceDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.test_partial_choice)
                .setItems(new String[]{getString(R.string.test_partial_verify), getString(R.string.test_partial_save)},
                        (dialog, index) -> {
                            test.choosePartialVerification(index == 0);
                            updateTest();
                        })
                .setCancelable(false)
                .show();
        partialChoiceDialog.setOnDismissListener(ignored -> partialChoiceDialog = null);
    }

    private void updatePlayback(YoutubePlaybackRequest request) {
        if (request.status != null) {
            closePlayback();
            return;
        }
        if (request.launched) {
            if (request.leftApp && playbackChoiceDialog == null && hasWindowFocus()) {
                showPlaybackChoice(request);
            }
            return;
        }
        if (displayingPlayback != request) {
            closePlayback();
            displayingPlayback = request;
            if (request.service == null) {
                Intent consent = VpnService.prepare(this);
                if (consent == null) {
                    startPlaybackVpn(request);
                } else {
                    startActivityForResult(consent, REQUEST_PLAYBACK_VPN);
                }
            }
        }
        if (!request.ready || playbackChoiceDialog != null || !hasWindowFocus()) {
            return;
        }
        if (!request.waitingForLaunchChoice && request.openVideo(this)) {
            playbackOpened(request);
        } else if (!request.players.launchers.isEmpty()) {
            showPlaybackLaunchChoice(request);
        } else {
            openPlaybackBrowser(request);
        }
    }

    private void showPlaybackLaunchChoice(YoutubePlaybackRequest request) {
        request.waitingForLaunchChoice = true;
        AlertDialog.Builder choice = new AlertDialog.Builder(this)
                .setTitle(R.string.test_youtube_player)
                .setMessage(R.string.test_youtube_container_hint)
                .setPositiveButton(R.string.test_youtube_open_container, (dialog, which) -> {
                    if (request.status != null) {
                        return;
                    }
                    getSystemService(ClipboardManager.class).setPrimaryClip(
                            ClipData.newPlainText("YouTube", YoutubePlaybackRequest.VIDEO_URL));
                    if (request.openContainer(this)) {
                        playbackOpened(request);
                    } else {
                        openPlaybackBrowser(request);
                    }
                })
                .setNeutralButton(R.string.test_youtube_skip,
                        (dialog, which) -> request.finish(YoutubePlaybackRequest.SKIPPED))
                .setCancelable(false);
        if (!request.players.browsers.isEmpty()) {
            choice.setNegativeButton(R.string.test_youtube_open_browser,
                    (dialog, which) -> openPlaybackBrowser(request));
        }
        playbackChoiceDialog = choice.show();
        playbackChoiceDialog.setOnDismissListener(ignored -> playbackChoiceDialog = null);
    }

    private void openPlaybackBrowser(YoutubePlaybackRequest request) {
        if (request.status != null) {
            return;
        }
        if (request.openBrowser(this)) {
            playbackOpened(request);
        } else {
            request.finish("player_unavailable");
        }
    }

    private void playbackOpened(YoutubePlaybackRequest request) {
        request.launched = true;
        Toast.makeText(this, R.string.test_youtube_return, Toast.LENGTH_LONG).show();
    }

    private void showPlaybackChoice(YoutubePlaybackRequest request) {
        playbackChoiceDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.test_youtube_result_question)
                .setMessage(request.browserPlayback
                        ? R.string.test_youtube_browser_result_hint : R.string.test_youtube_result_hint)
                .setPositiveButton(R.string.test_youtube_yes,
                        (dialog, which) -> request.finish(YoutubePlaybackRequest.CONFIRMED))
                .setNegativeButton(R.string.test_youtube_no,
                        (dialog, which) -> request.finish(YoutubePlaybackRequest.REJECTED))
                .setNeutralButton(R.string.test_youtube_skip,
                        (dialog, which) -> request.finish(YoutubePlaybackRequest.SKIPPED))
                .setCancelable(false)
                .show();
        playbackChoiceDialog.setOnDismissListener(ignored -> playbackChoiceDialog = null);
    }

    private void startPlaybackVpn(YoutubePlaybackRequest request) {
        if (request == null || request.status != null || request != ConfigTester.playbackRequest()) {
            return;
        }
        Intent intent = new Intent(this, BypassVpnService.class).setAction(BypassVpnService.ACTION_YOUTUBE_PLAYBACK);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (RuntimeException e) {
            request.finish("vpn_error");
        }
    }

    private void closePlayback() {
        if (playbackChoiceDialog != null) {
            playbackChoiceDialog.dismiss();
            playbackChoiceDialog = null;
        }
        displayingPlayback = null;
    }

    private void closeTestDialog() {
        if (testDialog != null) {
            testDialog.dismiss();
            testDialog = null;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void showSaveProfile(ConfigTester test) {
        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(60)});
        name.setHint(R.string.profile_name_hint);
        FrameLayout field = new FrameLayout(this);
        int margin = Math.round(24 * getResources().getDisplayMetrics().density);
        field.setPadding(margin, 0, margin, 0);
        field.addView(name, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.profile_save_title)
                .setMessage(test.partial()
                        ? test.partialVerificationMessage() + "\n\n" + getString(R.string.profile_provider_hint)
                        : getString(R.string.profile_provider_hint))
                .setView(field)
                .setPositiveButton(R.string.profile_save, null)
                .setNegativeButton(android.R.string.cancel, (ignored, which) -> test.markShown())
                .create();
        dialog.setCanceledOnTouchOutside(false);
        saveProfileDialog = dialog;
        dialog.setOnCancelListener(ignored -> test.markShown());
        dialog.setOnDismissListener(ignored -> saveProfileDialog = null);
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = name.getText().toString().trim();
            if (!Data.validProfileLabel(label)) {
                name.setError(getString(R.string.profile_name_invalid));
                return;
            }
            try {
                test.saveDraft(label);
            } catch (IOException e) {
                name.setError(e.getMessage());
                return;
            }
            test.markShown();
            dialog.dismiss();
            showTestResults(test);
        }));
        dialog.show();
    }

    private void showTestResults(ConfigTester test) {
        if (test.cancelled()) {
            return;
        }
        if (test.partial() && test.generatedName() != null) {
            String name = test.generatedName();
            loadStrategies();
            new AlertDialog.Builder(this)
                    .setTitle(R.string.test_title)
                    .setMessage(getString(R.string.profile_partial_saved, Data.strategyLabel(this, name)))
                    .setNeutralButton(R.string.profile_send_mail, (dialog, which) -> ProfileShare.compose(this, name))
                    .setPositiveButton(android.R.string.ok, null)
                    .show().setCanceledOnTouchOutside(false);
            return;
        }
        boolean sameNetwork = test.sameNetwork();
        if (!sameNetwork && test.generatedName() == null) {
            AppState.set(AppState.phase, AppState.strategy, getString(R.string.test_network_changed));
            return;
        }
        if (test.error() != null || test.results().isEmpty()) {
            AppState.set(AppState.phase, AppState.strategy, getString(R.string.test_failed, String.valueOf(test.error())));
            return;
        }
        List<ConfigTester.Result> results = test.results();
        ConfigTester.Result best = results.get(0);
        int total = test.total();
        ConfigTester.Result baseline = test.baseline();
        int direct = baseline.ok;
        int freezeTotal = test.freezeTotal();
        // как в Linux-версии: сначала сайты, при равенстве - меньше фризов
        boolean helps = best.name.equals(test.generatedName()) || best.ok > direct || (best.ok == direct && (
                best.frozenPermille() < baseline.frozenPermille()
                || (best.frozenPermille() == baseline.frozenPermille() && best.video != null
                && baseline.video != null && best.video.klass() < baseline.video.klass())));
        // конфиг запоминается для той сети, в которой шла проверка
        showKind(test.kind());
        if (helps && sameNetwork) {
            selectStrategy(best.name);
        }
        if (!names.contains(best.name)) {
            loadStrategies();
        }
        List<String> rows = new ArrayList<>();
        for (ConfigTester.Result result : results) {
            int frozen = result.freeze == null ? 0 : result.freeze.frozen;
            int checked = result.freeze == null ? 0 : result.freeze.total();
            String row = result.ttl > 0
                    ? getString(R.string.test_row_ttl, result.ok, total, Data.strategyLabel(this, result.name), frozen, checked, result.ttl)
                    : getString(R.string.test_row, result.ok, total, Data.strategyLabel(this, result.name), frozen, checked);
            rows.add(result.video == null ? row : row + " · " + result.video.text(this));
        }
        TextView header = new TextView(this);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        header.setPadding(padding, padding / 2, padding, padding / 2);
        int bestFrozen = best.freeze == null ? 0 : best.freeze.frozen;
        int directFrozen = baseline.freeze == null ? 0 : baseline.freeze.frozen;
        header.setText(helps
                ? (sameNetwork
                        ? (best.freeze == null
                                ? getString(R.string.test_chosen_sites, Data.strategyLabel(this, best.name), best.ok, total)
                                : getString(R.string.test_chosen, Data.strategyLabel(this, best.name), best.ok, total,
                                        bestFrozen, freezeTotal, direct, directFrozen, test.freezeTargets()))
                        : getString(R.string.profile_saved_network_changed, Data.strategyLabel(this, best.name)))
                : getString(R.string.test_none, direct, total, directFrozen, freezeTotal));
        if (test.skippedFreeze()) {
            header.append(getString(R.string.test_freeze_skipped));
        }
        if (baseline.video != null) {
            header.append(getString(R.string.video_baseline, baseline.video.text(this)));
        }
        if (test.youtubePlaybackConfirmed()) {
            if (test.total() == 0 && best.freeze == null && best.name.equals(selected())) {
                header.setText(getString(R.string.test_youtube_profile_verified, Data.strategyLabel(this, best.name)));
            } else {
                header.append(getString(R.string.test_combined_youtube_confirmed));
            }
        } else if (test.youtubePlaybackSkipped()) {
            header.append(getString(R.string.test_combined_youtube_skipped));
        } else if (test.checksYoutube() && best.name.equals(test.generatedName())) {
            header.append(getString(R.string.test_combined_udp_confirmed));
        }
        ListView rowsView = new ListView(this);
        rowsView.addHeaderView(header, null, false);
        rowsView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, rows));
        AlertDialog.Builder resultDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.test_title)
                .setView(rowsView)
                .setPositiveButton(android.R.string.ok, null);
        if (best.name.equals(test.generatedName())) {
            resultDialog.setNeutralButton(R.string.profile_send_mail, (item, which) -> ProfileShare.compose(this, best.name));
        }
        AlertDialog dialog = resultDialog.show();
        dialog.setCanceledOnTouchOutside(false);
        rowsView.setOnItemClickListener((parent, view, position, id) -> {
            // первая строка списка - заголовок
            if (sameNetwork && test.sameNetwork()) {
                selectStrategy(results.get(position - rowsView.getHeaderViewsCount()).name);
            }
            dialog.dismiss();
        });
    }

    private void selectStrategy(String name) {
        onStrategyPicked(name);
    }

    /** Какая Wi-Fi сеть сейчас и, если её имя скрыто, кнопка, чтобы дать доступ. */
    private void updateWifiHint() {
        updateWifiHint(NetKind.wifiId(this));
    }

    private void updateWifiHint(NetKind.WifiId wifi) {
        String text = getString(R.string.hint_vpn);
        if (wifi != null) {
            text += " " + (wifi.ssid != null ? getString(R.string.hint_wifi_named, wifi.ssid)
                    : getString(R.string.hint_wifi_network, wifi.gateway));
        }
        if (!text.contentEquals(hint.getText())) {
            hint.setText(text);
        }
        boolean backgroundMissing = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED;
        wifiNameAccess.setVisibility(wifi != null && (wifi.ssid == null || backgroundMissing) ? View.VISIBLE : View.GONE);
    }

    /**
     * Доступ к имени Wi-Fi по шагам: сначала местоположение, затем «Разрешить всегда» (без него служба в фоне имени
     * не узнает), и включённая геолокация.
     */
    private void requestWifiName() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_LOCATION);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.wifi_background_title)
                    .setMessage(R.string.wifi_background_text)
                    .setPositiveButton(R.string.wifi_background_go, (dialog, which) -> requestPermissions(
                            new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQUEST_BACKGROUND_LOCATION))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        android.location.LocationManager location = getSystemService(android.location.LocationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && location != null && !location.isLocationEnabled()) {
            Toast.makeText(this, R.string.wifi_location_off, Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                // нет такого экрана: подсказка уже показана
            }
        }
        updateWifiHint();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_LOCATION || requestCode == REQUEST_BACKGROUND_LOCATION) {
            boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && requestCode == REQUEST_LOCATION) {
                // следующий шаг: «Разрешить всегда» и геолокация
                requestWifiName();
            }
            // теперь сеть может узнаваться по имени: у неё своя запись выбора
            showKind(editingKind);
        }
    }

    /** Карточка с настройками, из-за которых система может останавливать обход. */
    private void updateBackground() {
        BackgroundChecks.refreshNotification(this);
        List<BackgroundChecks.Issue> issues = BackgroundChecks.issues(this);
        bgCard.setVisibility(issues.isEmpty() ? View.GONE : View.VISIBLE);
        bgButtons.removeAllViews();
        if (issues.isEmpty()) {
            return;
        }
        StringBuilder text = new StringBuilder(getString(R.string.bg_card_text));
        boolean unverifiable = false;
        int margin = (int) (8 * getResources().getDisplayMetrics().density);
        for (BackgroundChecks.Issue issue : issues) {
            text.append("\n\n• ").append(issue.title).append(". ").append(issue.text);
            TextView button = (TextView) getLayoutInflater().inflate(R.layout.item_tonal_button, bgButtons, false);
            button.setText(issue.title + ": " + issue.button);
            button.setOnClickListener(v -> {
                try {
                    startActivity(issue.action);
                } catch (ActivityNotFoundException | SecurityException e) {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                }
            });
            android.widget.LinearLayout.LayoutParams params = (android.widget.LinearLayout.LayoutParams) button.getLayoutParams();
            params.topMargin = margin;
            bgButtons.addView(button, params);
            unverifiable |= issue.unverifiable;
        }
        if (unverifiable) {
            TextView confirm = (TextView) getLayoutInflater().inflate(R.layout.item_tonal_button, bgButtons, false);
            confirm.setText(R.string.bg_confirm);
            confirm.setOnClickListener(v -> {
                BackgroundChecks.confirmUnverifiable(this);
                updateBackground();
            });
            android.widget.LinearLayout.LayoutParams params = (android.widget.LinearLayout.LayoutParams) confirm.getLayoutParams();
            params.topMargin = margin;
            bgButtons.addView(confirm, params);
        }
        bgText.setText(text);
    }

    private void onToggle() {
        if (AppState.phase == AppState.Phase.OFF) {
            start();
        } else {
            startService(new Intent(this, BypassVpnService.class).setAction(BypassVpnService.ACTION_STOP));
        }
    }

    private void showProfileActions(String name) {
        new AlertDialog.Builder(this)
                .setTitle(Data.strategyLabel(this, name))
                .setItems(new String[]{getString(R.string.profile_send_mail), getString(R.string.profile_export),
                        getString(R.string.profile_delete)}, (dialog, which) -> {
                    switch (which) {
                        case 0: ProfileShare.compose(this, name); break;
                        case 1: openProfileExport(name); break;
                        case 2: confirmProfileDeletion(name); break;
                        default: break;
                    }
                })
                .show();
    }

    private void confirmProfileDeletion(String name) {
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.profile_delete_confirm, Data.strategyLabel(this, name)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.profile_delete, (dialog, which) -> deleteProfile(name))
                .show();
    }

    private void deleteProfile(String name) {
        boolean wasTgStrategy = name.equals(TgProxySettings.strategy(this));
        boolean restartVpn = AppState.phase != AppState.Phase.OFF
                && (name.equals(AppState.strategy) || name.equals(Data.strategyFor(this, NetKind.current(this))));
        try {
            Data.deleteGenerated(this, name);
        } catch (IOException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        if (wasTgStrategy) {
            TgProxySettings.setStrategy(this, TgEngine.DIRECT);
        }
        loadStrategies();
        updateTelegram();
        if (restartVpn) {
            start();
        }
        Toast.makeText(this, R.string.profile_deleted, Toast.LENGTH_SHORT).show();
    }

    private void openProfileImport() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        openProfilePicker(intent, REQUEST_PROFILE_IMPORT);
    }

    private void pickProfileToExport() {
        List<String> profiles = Data.generatedStrategies(this, "auto-");
        profiles.addAll(Data.generatedStrategies(this, "tg-auto-"));
        if (profiles.isEmpty()) {
            Toast.makeText(this, R.string.profile_export_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        profiles.sort((a, b) -> Data.compareNatural(Data.strategyLabel(this, a), Data.strategyLabel(this, b)));
        String[] labels = new String[profiles.size()];
        for (int i = 0; i < profiles.size(); i++) {
            labels[i] = Data.strategyLabel(this, profiles.get(i));
        }
        new AlertDialog.Builder(this).setTitle(R.string.profile_export_choose)
                .setItems(labels, (dialog, which) -> openProfileExport(profiles.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void openProfileExport(String name) {
        java.io.File file = Data.generatedFile(this, name);
        if (file == null || !file.isFile()) {
            Toast.makeText(this, R.string.profile_share_missing, Toast.LENGTH_LONG).show();
            return;
        }
        pendingExport = name;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, Data.strategyLabel(this, name) + Data.EXT_VPN);
        if (!openProfilePicker(intent, REQUEST_PROFILE_EXPORT)) {
            pendingExport = null;
        }
    }

    private boolean openProfilePicker(Intent intent, int request) {
        try {
            startActivityForResult(intent, request);
            return true;
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.profile_file_picker_missing, Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void transferProfile(Uri uri, String exportName) {
        boolean importing = exportName == null;
        android.content.Context context = getApplicationContext();
        new Thread(() -> {
            String message;
            boolean imported = false;
            try {
                if (importing) {
                    String name = ProfileTransfer.importFile(context, uri);
                    message = context.getString(R.string.profile_import_done, Data.strategyLabel(context, name));
                    imported = true;
                } else {
                    ProfileTransfer.exportFile(context, exportName, uri);
                    message = context.getString(R.string.profile_export_done);
                }
            } catch (IOException | RuntimeException e) {
                message = e.getMessage();
                if (message == null || e instanceof RuntimeException) {
                    message = context.getString(importing ? R.string.profile_import_failed : R.string.profile_export_failed);
                }
            }
            String result = message;
            boolean refresh = imported;
            runOnUiThread(() -> {
                if (!isDestroyed()) {
                    if (refresh) {
                        loadStrategies();
                    }
                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                }
            });
        }, "profile-transfer").start();
    }

    private void onStrategyPicked(String name) {
        Data.setStrategyFor(this, editingKind, name);
        adapter.notifyDataSetChanged();
        // конфиг применяется сразу: смена при перебоях должна быть в одно касание. Выбор для другой сети подождёт её
        if (AppState.phase != AppState.Phase.OFF && editingKind.equals(NetKind.current(this))) {
            start();
        }
    }

    private void start() {
        Intent consent = VpnService.prepare(this);
        if (consent != null) {
            startActivityForResult(consent, REQUEST_VPN);
        } else {
            startVpn();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PROFILE_IMPORT || requestCode == REQUEST_PROFILE_EXPORT) {
            String exportName = pendingExport;
            if (requestCode == REQUEST_PROFILE_EXPORT) {
                pendingExport = null;
            }
            if (resultCode == RESULT_OK && data != null && data.getData() != null
                    && (requestCode == REQUEST_PROFILE_IMPORT || exportName != null)) {
                transferProfile(data.getData(), requestCode == REQUEST_PROFILE_EXPORT ? exportName : null);
            }
            return;
        }
        if (requestCode == REQUEST_PLAYBACK_VPN) {
            if (displayingPlayback != null) {
                if (resultCode == RESULT_OK) {
                    startPlaybackVpn(displayingPlayback);
                } else {
                    displayingPlayback.finish("vpn_denied");
                }
            }
            return;
        }
        if (requestCode == REQUEST_VPN) {
            if (resultCode == RESULT_OK) {
                startVpn();
            } else {
                AppState.set(AppState.Phase.OFF, null, getString(R.string.error_vpn_denied));
            }
        }
    }

    private void startVpn() {
        // без этого система и прошивка усыпляют обход: на Xiaomi и похожих телефонах особенно часто
        askBatteryExemption();
        // служба сама берёт конфиг той сети, в которой телефон сейчас
        Intent intent = new Intent(this, BypassVpnService.class).setAction(BypassVpnService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private final class ConfigAdapter extends android.widget.BaseAdapter {
        @Override
        public int getCount() {
            return names.size();
        }

        @Override
        public String getItem(int position) {
            return names.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView != null ? convertView
                    : LayoutInflater.from(parent.getContext()).inflate(R.layout.item_config, parent, false);
            String name = getItem(position);
            boolean chosen = name.equals(selected());
            ((TextView) row.findViewById(R.id.config_name)).setText(Data.strategyLabel(MainActivity.this, name));
            row.findViewById(R.id.config_check).setVisibility(chosen ? View.VISIBLE : View.INVISIBLE);
            row.setBackgroundResource(chosen ? R.drawable.bg_row_selected : R.drawable.bg_row);
            TextView detail = row.findViewById(R.id.config_detail);
            String score = Data.scoped(prefs, editingScopes, scope -> Data.scoreKey(scope, name));
            boolean recommended = name.equals(Data.recommended(editingKind));
            if (score != null) {
                String freeze = Data.scoped(prefs, editingScopes, scope -> Data.freezeKey(scope, name));
                String text = getString(recommended ? R.string.config_score_recommended : R.string.config_score, score);
                if (freeze != null) {
                    text += getString(R.string.config_freeze, freeze);
                }
                VideoTest.Score video = VideoTest.Score.decode(
                        Data.scoped(prefs, editingScopes, scope -> Data.videoKey(scope, name)));
                if (video != null) {
                    text += " · " + video.text(MainActivity.this);
                }
                detail.setText(text);
            } else if (recommended) {
                detail.setText(R.string.config_recommended);
            }
            detail.setVisibility(score != null || recommended ? View.VISIBLE : View.GONE);
            return row;
        }
    }

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
    }
}
