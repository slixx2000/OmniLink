#pragma once

#include <QDBusArgument>
#include <QDBusConnection>
#include <QDBusServiceWatcher>
#include <QObject>
#include <QTimer>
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
    QStringList addresses() const;
    int port() const { return 47821; }
    QString qtVersion() const { return qVersion(); }

    Q_INVOKABLE void refresh();
    Q_INVOKABLE void setPairing(bool on);
    Q_INVOKABLE void answerPairing(bool accept);
    // These return the daemon's error message, or an empty string on success.
    Q_INVOKABLE QString sendLink(const QString &id, const QString &url);
    Q_INVOKABLE QString unpair(const QString &id);

signals:
    void runningChanged();
    void phonesChanged();
    void pairingChanged();
    void requestChanged();
    void resultChanged();

private slots:
    void onBattery(const QString &id, bool known, uint percent, bool charging);
    void onPairingRequested(const QString &requestId, const QString &name, const QString &code);
    void onPairingEnded(const QString &id, const QString &name, bool paired);
    void onPropertiesChanged(const QString &interface, const QVariantMap &changed, const QStringList &invalidated);

private:
    QDBusMessage call(const QString &method, const QVariantList &arguments = {}) const;
    QVariant property(const QString &name) const;
    void setRunning(bool running);
    void updatePairing(bool on);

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
};
