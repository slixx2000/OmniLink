#pragma once

#include <QDBusArgument>
#include <QDBusConnection>
#include <QDBusServiceWatcher>
#include <QObject>
#include <QTimer>
#include <QUrl>
#include <QVariantList>
#include <QVariantMap>

// One entry of the daemon's Devices() reply, a(ssb).
struct Device {
    QString id;
    QString name;
    bool connected = false;
};
Q_DECLARE_METATYPE(Device)

QDBusArgument &operator<<(QDBusArgument &argument, const Device &device);
const QDBusArgument &operator>>(const QDBusArgument &argument, Device &device);

// One entry of the daemon's Photos() reply, a(xsxts) (feature 5.5).
struct Photo {
    qint64 id = 0;
    QString name;
    qint64 takenMs = 0;
    qulonglong size = 0;
    QString thumbnail; // a file path, or empty
};
Q_DECLARE_METATYPE(Photo)

QDBusArgument &operator<<(QDBusArgument &argument, const Photo &photo);
const QDBusArgument &operator>>(const QDBusArgument &argument, Photo &photo);

// The app's view of omnilinkd, through its D-Bus API (dev.omnilink.Daemon1 on
// the session bus). The app owns no connection to any phone: everything here
// is a call to the running daemon or one of its signals, and closing the
// window changes nothing in the daemon.
class Daemon : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool running READ running NOTIFY runningChanged)
    Q_PROPERTY(QVariantList phones READ phones NOTIFY phonesChanged)
    Q_PROPERTY(QString name READ name NOTIFY runningChanged)
    Q_PROPERTY(QString id READ id NOTIFY runningChanged)
    Q_PROPERTY(bool pairing READ pairing NOTIFY pairingChanged)
    Q_PROPERTY(qint64 pairingDeadline READ pairingDeadline NOTIFY pairingChanged)
    Q_PROPERTY(QVariantMap request READ request NOTIFY requestChanged)
    Q_PROPERTY(QString result READ result NOTIFY resultChanged)
    Q_PROPERTY(bool resultPaired READ resultPaired NOTIFY resultChanged)
    // Phone id → its latest file transfer, either direction: transferId,
    // name ("" when not started from this app), done, total, active, ok,
    // error.
    Q_PROPERTY(QVariantMap transfers READ transfers NOTIFY transfersChanged)
    Q_PROPERTY(QStringList addresses READ addresses CONSTANT)
    Q_PROPERTY(int port READ port CONSTANT)
    Q_PROPERTY(QString qtVersion READ qtVersion CONSTANT)

public:
    static constexpr const char *Service = "dev.omnilink.Daemon";
    static constexpr const char *Path = "/dev/omnilink/Daemon";
    static constexpr const char *Interface = "dev.omnilink.Daemon1";
    // How long SetPairing(true) lasts (server::PAIRING_WINDOW).
    static constexpr int PairingWindowMs = 2 * 60 * 1000;

    explicit Daemon(QDBusConnection bus = QDBusConnection::sessionBus(), QObject *parent = nullptr);

    bool running() const { return m_running; }
    QVariantList phones() const { return m_phones; }
    QString name() const { return m_name; }
    QString id() const { return m_id; }
    bool pairing() const { return m_pairing; }
    // When pairing mode ends, in ms since the epoch; 0 when unknown (it was
    // already on when the app started).
    qint64 pairingDeadline() const { return m_pairingDeadline; }
    QVariantMap request() const { return m_request; }
    QString result() const { return m_result; }
    bool resultPaired() const { return m_resultPaired; }
    QVariantMap transfers() const { return m_transfers; }
    QStringList addresses() const;
    int port() const { return 47821; }
    QString qtVersion() const { return qVersion(); }

    Q_INVOKABLE void refresh();
    Q_INVOKABLE void setPairing(bool on);
    Q_INVOKABLE void answerPairing(bool accept);
    // These return the daemon's error message, or an empty string on success.
    Q_INVOKABLE QString sendLink(const QString &id, const QString &url);
    Q_INVOKABLE QString unpair(const QString &id);
    Q_INVOKABLE QString sendFile(const QString &id, const QUrl &file);
    Q_INVOKABLE QString sendScreenshot(const QString &id);
    // RingPhone{true|false}; the daemon reports no ringing state.
    // The pairing QR code as a PNG data URL, empty without qrencode or an address.
    Q_INVOKABLE QString pairingQr() const;
    // What the QR code holds; the daemon's `pairing::invite_uri` builds the same.
    static QString inviteUri(const QString &id, const QStringList &hosts, int port);
    // Has the phone send an SMS (feature 5.3); smsEnded follows, once the
    // phone answers or 45 s pass.
    Q_INVOKABLE void sendSms(const QString &id, const QString &number, const QString &text);
    Q_INVOKABLE QString ring(const QString &id);
    Q_INVOKABLE QString stopRinging(const QString &id);
    // Remote input (feature 3.8): the phone may move the pointer and press
    // presentation keys. Each phone's entry has it as `remoteInput`, and
    // `controlling` while the phone is using it (RemoteInputActive).
    Q_INVOKABLE QString setRemoteInput(const QString &id, bool on);
    // Agent tasks (feature 4.7): the phone may start this computer's AI agent
    // with a prompt. Each phone's entry has it as `agentTasks`, and
    // `agentTask` while one it started runs (AgentTaskActive).
    Q_INVOKABLE QString setAgentTasks(const QString &id, bool on);
    // Viewing the screens (feature 7.7): the phone may see what this
    // computer's monitors show. Each phone's entry has it as `screenView`,
    // and `viewing` while the phone is looking (ScreenViewActive).
    Q_INVOKABLE QString setScreenView(const QString &id, bool on);
    // The presence lock (feature 3.6): lock this computer when the phone
    // leaves. Each phone's entry has it as `presenceLock`.
    Q_INVOKABLE QString setPresenceLock(const QString &id, bool on);
    // Cancels the phone's running transfer, if any.
    Q_INVOKABLE void cancelTransfer(const QString &id);
    // Browsing the phone's photos (feature 5.5). loadPhotos asks for the page
    // older than photo `before` (0: the newest) without blocking: the phone
    // makes thumbnails first. photosLoaded follows, with maps of id, name,
    // taken (ms), size and thumbnail (a file URL or ""), or the error.
    Q_INVOKABLE void loadPhotos(const QString &id, qint64 before);
    // Asks the phone to send one; it arrives like any file (transfers).
    Q_INVOKABLE QString fetchPhoto(const QString &id, qint64 photo);

signals:
    void runningChanged();
    void phonesChanged();
    void pairingChanged();
    void requestChanged();
    void resultChanged();
    void transfersChanged();
    void photosLoaded(const QString &id, qint64 before, const QVariantList &photos, const QString &error);
    // error is empty when the SMS went out.
    void smsEnded(const QString &id, const QString &error);

private slots:
    void onBattery(const QString &id, bool known, uint percent, bool charging);
    void onRemoteInputActive(const QString &id, bool active);
    void onAgentTaskActive(const QString &id, bool active);
    void onScreenViewActive(const QString &id, bool active);
    void onPairingRequested(const QString &requestId, const QString &name, const QString &code);
    void onPairingEnded(const QString &id, const QString &name, bool paired);
    void onTransferProgress(const QString &transferId, const QString &id, qulonglong done, qulonglong total);
    void onTransferEnded(const QString &transferId, const QString &id, bool ok, const QString &error);
    void onPropertiesChanged(const QString &interface, const QVariantMap &changed, const QStringList &invalidated);

private:
    QDBusMessage call(const QString &method, const QVariantList &arguments = {}) const;
    QVariant property(const QString &name) const;
    void setRunning(bool running);
    // Sets one key of a phone's entry, or re-reads all for an unknown phone.
    void setPhoneFlag(const QString &id, const QString &key, bool value);
    QString setSetting(const QString &method, const QString &id, bool on);
    void updatePairing(bool on);
    QString startTransfer(const QString &id, const QDBusMessage &reply, const QString &name);
    // The phone's entry for `transferId`, afresh if it held another one.
    QVariantMap transferEntry(const QString &id, const QString &transferId) const;
    void setTransfer(const QString &id, const QVariantMap &entry);

    QDBusConnection m_bus;
    QDBusServiceWatcher m_watcher;
    QTimer m_poll;
    bool m_running = false;
    QVariantList m_phones;
    QString m_name, m_id;
    bool m_pairing = false;
    qint64 m_pairingDeadline = 0;
    QVariantMap m_request;
    QString m_result;
    bool m_resultPaired = false;
    QVariantMap m_transfers;
};
