// Theme watching follows Omacut (MIT, David Heinemeier Hansson).
#include "theme.h"

#include <QColor>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QFontDatabase>
#include <QHash>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRegularExpression>
#include <QStandardPaths>
#include <cmath>

namespace {

// OmniLink's own palette, the phone app's: used whenever no Omarchy theme is found.
const QString Ink = "#08090a", Panel = "#17191c", Line = "#2a2d31", Paper = "#e8eaec", Dim = "#979da2",
              Mint = "#7ce3b6", Coral = "#ff8a80";

QString mix(const QString &from, const QString &to, double amount) {
    const QColor a(from), b(to);
    return QColor::fromRgbF(a.redF() + (b.redF() - a.redF()) * amount, a.greenF() + (b.greenF() - a.greenF()) * amount,
                            a.blueF() + (b.blueF() - a.blueF()) * amount)
        .name();
}

// WCAG relative luminance.
double luminance(const QColor &c) {
    auto linear = [](double v) { return v <= .04045 ? v / 12.92 : std::pow((v + .055) / 1.055, 2.4); };
    return .2126 * linear(c.redF()) + .7152 * linear(c.greenF()) + .0722 * linear(c.blueF());
}

double contrast(const QString &one, const QString &other) {
    const double a = luminance(QColor(one)), b = luminance(QColor(other));
    return (qMax(a, b) + .05) / (qMin(a, b) + .05);
}

} // namespace

Theme::Theme(const QString &directory, QObject *parent, const QString &hyprctl)
    : QObject(parent),
      m_directory(directory.isEmpty() ? QDir::homePath() + "/.local/state/omarchy/current" : directory) {
    m_debounce.setSingleShot(true);
    m_debounce.setInterval(80);
    connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this, [this] { m_debounce.start(); });
    connect(&m_watcher, &QFileSystemWatcher::fileChanged, this, [this] { m_debounce.start(); });
    connect(&m_debounce, &QTimer::timeout, this, &Theme::reload);

    // Corners follow Hyprland's effective rounding, which themes and personal
    // overrides can both set, so ask hyprctl rather than reading its config.
    // Without Hyprland the corners stay sharp, like Omarchy's default.
    m_hyprctl = !hyprctl.isEmpty() ? hyprctl
              : directory.isEmpty() && !qEnvironmentVariableIsEmpty("HYPRLAND_INSTANCE_SIGNATURE")
                  ? QStandardPaths::findExecutable("hyprctl") : QString();
    m_roundingTimeout.setSingleShot(true);
    m_roundingTimeout.setInterval(500);
    connect(&m_roundingTimeout, &QTimer::timeout, &m_roundingProcess, &QProcess::kill);
    connect(&m_roundingProcess, &QProcess::errorOccurred, this, [this] { m_roundingTimeout.stop(); });
    connect(&m_roundingProcess, &QProcess::finished, this, [this](int code, QProcess::ExitStatus status) {
        m_roundingTimeout.stop();
        const auto value = QJsonDocument::fromJson(m_roundingProcess.readAllStandardOutput()).object().value("int");
        if (code != 0 || status != QProcess::NormalExit || !value.isDouble() || value.toInt(-1) < 0)
            return;
        if (value.toInt() != m_radius) {
            m_radius = value.toInt();
            emit changed();
        }
    });
    m_roundingPoll.setInterval(1000);
    connect(&m_roundingPoll, &QTimer::timeout, this, &Theme::refreshRounding);
    if (!m_hyprctl.isEmpty())
        m_roundingPoll.start();
    reload();
}

Theme::~Theme() {
    if (m_roundingProcess.state() != QProcess::NotRunning) {
        m_roundingProcess.kill();
        m_roundingProcess.waitForFinished(1000);
    }
}

void Theme::refreshRounding() {
    if (m_hyprctl.isEmpty() || m_roundingProcess.state() != QProcess::NotRunning)
        return;
    m_roundingProcess.start(m_hyprctl, {"-j", "getoption", "decoration:rounding"});
    m_roundingTimeout.start();
}

// Cards and hairlines are a step from the background toward the text, so
// they work on light Omarchy themes as well as dark ones.
// As on the phone (Palette.from): the first step that sets a card apart by its
// surface alone (1.14:1), so cards need no border on any theme.
QString Theme::card() const {
    if (!m_omarchy)
        return Panel;
    QString result = mix(m_background, m_text, 0.06);
    for (int step = 7; step <= 20 && contrast(result, m_background) < 1.14; ++step)
        result = mix(m_background, m_text, step / 100.0);
    return result;
}
QString Theme::line() const { return m_omarchy ? mix(m_background, m_text, 0.16) : Line; }
QString Theme::dim() const { return m_omarchy ? readable(mix(m_text, m_background, 0.35)) : Dim; }

// Many Omarchy themes have a red or an accent too close to the background to
// read as text: move it toward the text colour until it reads on a card (4.5:1).
QString Theme::readable(const QString &color) const {
    QString result = color;
    for (int step = 1; m_omarchy && step <= 20 && contrast(result, card()) < 4.5; ++step)
        result = mix(color, m_text, step / 20.0);
    return result;
}

// Black or white, whichever reads on the accent.
QString Theme::accentForeground() const { return luminance(QColor(m_accent)) > .179 ? "black" : "white"; }

// The system monospace font, which Omarchy sets to the theme's font
// (omarchy-font-set writes the fontconfig monospace alias).
QString Theme::mono() const { return QFontDatabase::systemFont(QFontDatabase::FixedFont).family(); }

void Theme::reload() {
    refreshRounding();
    const auto paths = m_watcher.files() + m_watcher.directories();
    if (!paths.isEmpty())
        m_watcher.removePaths(paths);

    // A theme switch replaces symlinks and files, so watch the parents too and
    // re-arm after every change. Watching the nearest existing ancestor means
    // installing Omarchy later works without restarting the app.
    QString ancestor = m_directory;
    while (!QFileInfo::exists(ancestor) && ancestor != "/")
        ancestor = QFileInfo(ancestor).absolutePath();
    QStringList candidates{ancestor, QFileInfo(ancestor).absolutePath(), m_directory, m_directory + "/theme",
                           m_directory + "/theme/colors.toml"};
    candidates.removeDuplicates();
    for (const auto &path : candidates)
        if (QFileInfo::exists(path))
            m_watcher.addPath(path);

    QHash<QString, QString> colors;
    QFile file(m_directory + "/theme/colors.toml");
    if (file.open(QIODevice::ReadOnly)) {
        static const QRegularExpression entry(R"re(^\s*([a-z_]+)\s*=\s*["']([^"']*)["'])re",
                                              QRegularExpression::MultilineOption);
        auto it = entry.globalMatch(QString::fromUtf8(file.readAll()));
        while (it.hasNext()) {
            const auto match = it.next();
            colors.insert(match.captured(1), match.captured(2));
        }
    }
    auto color = [&](const char *key) {
        const QString value = colors.value(key);
        return QColor::isValidColorName(value) && value.startsWith('#') ? QColor(value).name() : QString();
    };

    // An Omarchy theme needs at least its background, text and accent;
    // anything less is not one, and OmniLink's palette is used instead.
    const bool omarchy = !color("background").isEmpty() && !color("foreground").isEmpty() && !color("accent").isEmpty();
    const bool light = omarchy && colors.value("mode") == "light";
    const QString background = omarchy ? color("background") : Ink;
    const QString text = omarchy ? color("foreground") : Paper;
    const QString accent = omarchy ? color("accent") : Mint;
    const QString error = omarchy && !color("red").isEmpty() ? color("red") : Coral;
    if (omarchy == m_omarchy && light == m_light && background == m_background && text == m_text &&
        accent == m_accent && error == m_error)
        return;
    m_omarchy = omarchy;
    m_light = light;
    m_background = background;
    m_text = text;
    m_accent = accent;
    m_error = error;
    emit changed();
}
