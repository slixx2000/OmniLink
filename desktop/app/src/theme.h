#pragma once

#include <QFileSystemWatcher>
#include <QObject>
#include <QProcess>
#include <QTimer>

// The window's palette. On Omarchy it follows the current theme live
// (colors.toml: background, foreground, accent, red, mode) and Hyprland's
// window rounding; anywhere else it is OmniLink's own dark palette.
class Theme : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool omarchy READ omarchy NOTIFY changed)
    Q_PROPERTY(bool light READ light NOTIFY changed)
    Q_PROPERTY(QString background READ background NOTIFY changed)
    Q_PROPERTY(QString card READ card NOTIFY changed)
    Q_PROPERTY(QString line READ line NOTIFY changed)
    Q_PROPERTY(QString text READ text NOTIFY changed)
    Q_PROPERTY(QString dim READ dim NOTIFY changed)
    Q_PROPERTY(QString accent READ accent NOTIFY changed)
    Q_PROPERTY(QString accentText READ accentText NOTIFY changed)
    Q_PROPERTY(QString accentForeground READ accentForeground NOTIFY changed)
    Q_PROPERTY(QString highlight READ highlight NOTIFY changed)
    Q_PROPERTY(QString error READ error NOTIFY changed)
    Q_PROPERTY(QString mono READ mono CONSTANT)
    Q_PROPERTY(int radius READ radius NOTIFY changed)

public:
    explicit Theme(const QString &currentDirectory = {}, QObject *parent = nullptr, const QString &hyprctl = {});
    ~Theme() override;

    bool omarchy() const { return m_omarchy; }
    bool light() const { return m_light; }
    QString background() const { return m_background; }
    QString card() const;
    QString line() const;
    QString text() const { return m_text; }
    QString dim() const;
    QString accent() const { return m_accent; }
    // The accent for text; `accent` itself is for fills.
    QString accentText() const { return readable(m_accent); }
    QString accentForeground() const;
    // OmniLink's violet, used sparingly (the selected page); Omarchy themes
    // have no such role, so there it is the text colour.
    QString highlight() const { return m_omarchy ? m_text : QStringLiteral("#8b6cff"); }
    QString error() const { return readable(m_error); }
    QString mono() const;
    int radius() const { return m_radius; }

signals:
    void changed();

private:
    QString readable(const QString &color) const;
    void reload();
    void refreshRounding();

    QString m_directory;
    bool m_omarchy = false;
    bool m_light = false;
    QString m_background, m_text, m_accent, m_error;
    QFileSystemWatcher m_watcher;
    QTimer m_debounce;
    QString m_hyprctl;
    int m_radius = 0;
    QProcess m_roundingProcess;
    QTimer m_roundingPoll, m_roundingTimeout;
};
