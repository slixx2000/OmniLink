#include "daemon.h"

#include <QDBusConnectionInterface>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QDBusMetaType>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QDBusVariant>
#include <QDateTime>
#include <QFileInfo>
#include <QNetworkInterface>
#include <QProcess>

QDBusArgument &operator<<(QDBusArgument &argument, const Device &device) {
    argument.beginStructure();
    argument << device.id << device.name << device.connected;
    argument.endStructure();
    return argument;
}

const QDBusArgument &operator>>(const QDBusArgument &argument, Device &device) {
    argument.beginStructure();
    argument >> device.id >> device.name >> device.connected;
    argument.endStructure();
    return argument;
}

QDBusArgument &operator<<(QDBusArgument &argument, const Photo &photo) {
    argument.beginStructure();
    argument << photo.id << photo.name << photo.takenMs << photo.size << photo.thumbnail;
    argument.endStructure();
    return argument;
}

const QDBusArgument &operator>>(const QDBusArgument &argument, Photo &photo) {
    argument.beginStructure();
    argument >> photo.id >> photo.name >> photo.takenMs >> photo.size >> photo.thumbnail;
    argument.endStructure();
    return argument;
}

Daemon::Daemon(QDBusConnection bus, QObject *parent)
    : QObject(parent), m_bus(bus),
      m_watcher(Service, bus, QDBusServiceWatcher::WatchForRegistration | QDBusServiceWatcher::WatchForUnregistration) {
    qDBusRegisterMetaType<Device>();
    qDBusRegisterMetaType<QList<Device>>();
    qDBusRegisterMetaType<Photo>();
    qDBusRegisterMetaType<QList<Photo>>();

    // Signal subscriptions name the service, so they follow the daemon across
    // restarts; the watcher says when it comes and goes.
    m_bus.connect(Service, Path, Interface, "DevicesChanged", this, SLOT(refresh()));
    m_bus.connect(Service, Path, Interface, "BatteryChanged", this, SLOT(onBattery(QString, bool, uint, bool)));
    m_bus.connect(Service, Path, Interface, "RemoteInputActive", this, SLOT(onRemoteInputActive(QString, bool)));
    m_bus.connect(Service, Path, Interface, "AgentTaskActive", this, SLOT(onAgentTaskActive(QString, bool)));
    m_bus.connect(Service, Path, Interface, "ScreenViewActive", this, SLOT(onScreenViewActive(QString, bool)));
    m_bus.connect(Service, Path, Interface, "PairingRequested", this,
                  SLOT(onPairingRequested(QString, QString, QString)));
    m_bus.connect(Service, Path, Interface, "PairingEnded", this, SLOT(onPairingEnded(QString, QString, bool)));
    m_bus.connect(Service, Path, Interface, "TransferProgress", this,
                  SLOT(onTransferProgress(QString, QString, qulonglong, qulonglong)));
    m_bus.connect(Service, Path, Interface, "TransferEnded", this, SLOT(onTransferEnded(QString, QString, bool, QString)));
    m_bus.connect(Service, Path, "org.freedesktop.DBus.Properties", "PropertiesChanged", this,
                  SLOT(onPropertiesChanged(QString, QVariantMap, QStringList)));
    connect(&m_watcher, &QDBusServiceWatcher::serviceRegistered, this, [this] { setRunning(true); });
    connect(&m_watcher, &QDBusServiceWatcher::serviceUnregistered, this, [this] { setRunning(false); });

    // ponytail: clipboard sync has no signal of its own, so phones are re-read
    // every 15 s; a ClipboardSyncChanged signal would make this instant.
    m_poll.setInterval(15000);
    connect(&m_poll, &QTimer::timeout, this, &Daemon::refresh);
    m_poll.start();

    const auto interface = m_bus.isConnected() ? m_bus.interface() : nullptr;
    setRunning(interface && interface->isServiceRegistered(Service).value());
}

QDBusMessage Daemon::call(const QString &method, const QVariantList &arguments) const {
    auto message = QDBusMessage::createMethodCall(Service, Path, Interface, method);
    message.setArguments(arguments);
    // ponytail: blocking calls to a local daemon, cut short after 2 s; go
    // asynchronous if a slow daemon ever freezes the window.
    return m_bus.call(message, QDBus::Block, 2000);
}

QVariant Daemon::property(const QString &name) const {
    auto message = QDBusMessage::createMethodCall(Service, Path, "org.freedesktop.DBus.Properties", "Get");
    message.setArguments({QString(Interface), name});
    const auto reply = m_bus.call(message, QDBus::Block, 2000);
    if (reply.type() != QDBusMessage::ReplyMessage || reply.arguments().isEmpty())
        return {};
    return reply.arguments().first().value<QDBusVariant>().variant();
}

void Daemon::setRunning(bool running) {
    if (running) {
        // An older daemon has no Name or Id; they stay empty.
        m_name = property("Name").toString();
        m_id = property("Id").toString();
        updatePairing(property("Pairing").toBool());
    } else {
        m_name.clear();
        m_id.clear();
        updatePairing(false);
        if (!m_request.isEmpty()) {
            m_request.clear();
            emit requestChanged();
        }
    }
    m_running = running;
    emit runningChanged();
    refresh();
}

void Daemon::refresh() {
    QVariantList phones;
    if (m_running) {
        const auto reply = call("Devices");
        if (reply.type() == QDBusMessage::ReplyMessage && !reply.arguments().isEmpty()) {
            const auto devices = qdbus_cast<QList<Device>>(reply.arguments().first());
            for (const auto &device : devices) {
                QVariantMap phone{{"id", device.id},     {"name", device.name}, {"connected", device.connected},
                                  {"known", false},      {"percent", 0},        {"charging", false},
                                  {"clipboard", false},  {"remoteInput", false}, {"controlling", false},
                                  {"agentTasks", false}, {"agentTask", false},   {"presenceLock", false},
                                  {"screenView", false}, {"viewing", false}};
                const auto remote = call("RemoteInput", {device.id}).arguments();
                phone["remoteInput"] = !remote.isEmpty() && remote.first().toBool();
                const auto tasks = call("AgentTasks", {device.id}).arguments();
                phone["agentTasks"] = !tasks.isEmpty() && tasks.first().toBool();
                const auto view = call("ScreenView", {device.id}).arguments();
                phone["screenView"] = !view.isEmpty() && view.first().toBool();
                const auto presence = call("PresenceLock", {device.id}).arguments();
                phone["presenceLock"] = !presence.isEmpty() && presence.first().toBool();
                if (device.connected) {
                    const auto battery = call("Battery", {device.id}).arguments();
                    if (battery.size() == 3) {
                        phone["known"] = battery[0].toBool();
                        phone["percent"] = battery[1].toUInt();
                        phone["charging"] = battery[2].toBool();
                    }
                    const auto clipboard = call("Clipboard", {device.id}).arguments();
                    phone["clipboard"] = !clipboard.isEmpty() && clipboard.first().toBool();
                    const auto controlling = call("Controlling", {device.id}).arguments();
                    phone["controlling"] = !controlling.isEmpty() && controlling.first().toBool();
                    const auto task = call("AgentTaskRunning", {device.id}).arguments();
                    phone["agentTask"] = !task.isEmpty() && task.first().toBool();
                    const auto viewing = call("Viewing", {device.id}).arguments();
                    phone["viewing"] = !viewing.isEmpty() && viewing.first().toBool();
                }
                phones.append(phone);
            }
        }
    }
    if (phones != m_phones) {
        m_phones = phones;
        emit phonesChanged();
    }
}

void Daemon::onBattery(const QString &id, bool known, uint percent, bool charging) {
    for (auto &entry : m_phones) {
        auto phone = entry.toMap();
        if (phone["id"] != id)
            continue;
        phone["known"] = known;
        phone["percent"] = percent;
        phone["charging"] = charging;
        entry = phone;
        emit phonesChanged();
        return;
    }
    refresh();
}

void Daemon::onRemoteInputActive(const QString &id, bool active) { setPhoneFlag(id, "controlling", active); }

void Daemon::onAgentTaskActive(const QString &id, bool active) { setPhoneFlag(id, "agentTask", active); }

void Daemon::onScreenViewActive(const QString &id, bool active) { setPhoneFlag(id, "viewing", active); }

void Daemon::setPhoneFlag(const QString &id, const QString &key, bool value) {
    for (auto &entry : m_phones) {
        auto phone = entry.toMap();
        if (phone["id"] != id)
            continue;
        phone[key] = value;
        entry = phone;
        emit phonesChanged();
        return;
    }
    refresh();
}

void Daemon::setPairing(bool on) {
    call("SetPairing", {on});
    // SetPairing(true) restarts the window even when pairing mode was on.
    if (on) {
        m_pairingDeadline = QDateTime::currentMSecsSinceEpoch() + PairingWindowMs;
        emit pairingChanged();
    }
    updatePairing(property("Pairing").toBool());
}

void Daemon::updatePairing(bool on) {
    if (on == m_pairing)
        return;
    m_pairing = on;
    // Seen turning on: the daemon's window starts now. Already on when the
    // app connected: the deadline is unknown.
    m_pairingDeadline = on && m_running ? QDateTime::currentMSecsSinceEpoch() + PairingWindowMs : 0;
    emit pairingChanged();
}

void Daemon::onPropertiesChanged(const QString &interface, const QVariantMap &changed, const QStringList &) {
    if (interface == Interface && changed.contains("Pairing"))
        updatePairing(changed.value("Pairing").toBool());
}

void Daemon::onPairingRequested(const QString &requestId, const QString &name, const QString &code) {
    m_request = {{"requestId", requestId}, {"name", name}, {"code", code}, {"answered", false}};
    emit requestChanged();
}

void Daemon::answerPairing(bool accept) {
    if (m_request.isEmpty())
        return;
    // An error means the notification answered first; the daemon's
    // PairingEnded closes the prompt either way.
    call("AnswerPairing", {m_request["requestId"], accept});
    m_request["answered"] = true;
    emit requestChanged();
}

void Daemon::onPairingEnded(const QString &, const QString &name, bool paired) {
    m_result = paired ? tr("Paired with %1").arg(name) : tr("Pairing with %1 was cancelled").arg(name);
    m_resultPaired = paired;
    emit resultChanged();
    if (!m_request.isEmpty() && m_request["name"] == name) {
        m_request.clear();
        emit requestChanged();
    }
}

QString Daemon::sendLink(const QString &id, const QString &url) {
    const auto reply = call("SendLink", {id, url.trimmed()});
    return reply.type() == QDBusMessage::ErrorMessage ? reply.errorMessage() : QString();
}

void Daemon::sendSms(const QString &id, const QString &number, const QString &text) {
    auto message = QDBusMessage::createMethodCall(Service, Path, Interface, "SendSms");
    message.setArguments({id, number.trimmed(), text});
    // Not blocking: the phone's radio takes seconds.
    auto watcher = new QDBusPendingCallWatcher(m_bus.asyncCall(message, 45000), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, id](QDBusPendingCallWatcher *call) {
        QDBusPendingReply<> reply = *call;
        emit smsEnded(id, reply.isError() ? reply.error().message() : QString());
        call->deleteLater();
    });
}

QString Daemon::ring(const QString &id) {
    const auto reply = call("Ring", {id});
    return reply.type() == QDBusMessage::ErrorMessage ? reply.errorMessage() : QString();
}

QString Daemon::stopRinging(const QString &id) {
    const auto reply = call("StopRinging", {id});
    return reply.type() == QDBusMessage::ErrorMessage ? reply.errorMessage() : QString();
}

QString Daemon::setRemoteInput(const QString &id, bool on) { return setSetting("SetRemoteInput", id, on); }

QString Daemon::setAgentTasks(const QString &id, bool on) { return setSetting("SetAgentTasks", id, on); }

QString Daemon::setScreenView(const QString &id, bool on) { return setSetting("SetScreenView", id, on); }

QString Daemon::setPresenceLock(const QString &id, bool on) { return setSetting("SetPresenceLock", id, on); }

QString Daemon::setSetting(const QString &method, const QString &id, bool on) {
    const auto reply = call(method, {id, on});
    if (reply.type() == QDBusMessage::ErrorMessage)
        return reply.errorMessage();
    refresh();
    return {};
}

QString Daemon::unpair(const QString &id) {
    const auto reply = call("Unpair", {id});
    if (reply.type() == QDBusMessage::ErrorMessage)
        return reply.errorMessage();
    refresh();
    return {};
}

// The computer's IPv4 addresses with their interfaces, for connecting by
// hand: what `omnilinkd pair` prints (`ip -o -4 addr show scope global`).
QStringList Daemon::addresses() const {
    QStringList addresses;
    for (const auto &interface : QNetworkInterface::allInterfaces()) {
        if (!(interface.flags() & QNetworkInterface::IsUp) || (interface.flags() & QNetworkInterface::IsLoopBack))
            continue;
        for (const auto &entry : interface.addressEntries()) {
            const auto ip = entry.ip();
            if (ip.protocol() == QAbstractSocket::IPv4Protocol && !ip.isLoopback() && !ip.isLinkLocal())
                addresses.append(ip.toString() + "  " + interface.name());
        }
    }
    return addresses;
}

QString Daemon::inviteUri(const QString &id, const QStringList &hosts, int port) {
    return QString("omnilink://pair?id=%1&port=%2&hosts=%3").arg(id).arg(port).arg(hosts.join(','));
}

QString Daemon::pairingQr() const {
    QStringList hosts;
    for (const auto &address : addresses())
        hosts.append(address.section(' ', 0, 0));
    if (hosts.isEmpty() || id().isEmpty())
        return {};
    QProcess qrencode;
    qrencode.start("qrencode", {"-t", "PNG", "-s", "6", "-m", "2", "-o", "-", inviteUri(id(), hosts, port())});
    if (!qrencode.waitForFinished(2000) || qrencode.exitCode() != 0)
        return {};
    return "data:image/png;base64," + QString::fromLatin1(qrencode.readAllStandardOutput().toBase64());
}

void Daemon::loadPhotos(const QString &id, qint64 before) {
    auto message = QDBusMessage::createMethodCall(Service, Path, Interface, "Photos");
    message.setArguments({id, before, 30u});
    // The daemon waits up to 20 s for the phone.
    auto *watcher = new QDBusPendingCallWatcher(m_bus.asyncCall(message, 25000), this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, id, before](QDBusPendingCallWatcher *call) {
        call->deleteLater();
        QDBusPendingReply<QList<Photo>> reply = *call;
        if (reply.isError())
            return emit photosLoaded(id, before, {}, reply.error().message());
        QVariantList photos;
        for (const auto &photo : reply.value())
            photos << QVariantMap{{"id", photo.id},
                                  {"name", photo.name},
                                  {"taken", photo.takenMs},
                                  {"size", photo.size},
                                  {"thumbnail", photo.thumbnail.isEmpty() ? QString() : QUrl::fromLocalFile(photo.thumbnail).toString()}};
        emit photosLoaded(id, before, photos, QString());
    });
}

QString Daemon::fetchPhoto(const QString &id, qint64 photo) {
    const auto reply = call("FetchPhoto", {id, photo});
    return reply.type() == QDBusMessage::ErrorMessage ? reply.errorMessage() : QString();
}

QString Daemon::sendFile(const QString &id, const QUrl &file) {
    const auto path = file.isLocalFile() ? file.toLocalFile() : file.toString();
    return startTransfer(id, call("SendFile", {id, path}), QFileInfo(path).fileName());
}

QString Daemon::sendScreenshot(const QString &id) {
    return startTransfer(id, call("SendScreenshot", {id}), tr("the last screenshot"));
}

QString Daemon::startTransfer(const QString &id, const QDBusMessage &reply, const QString &name) {
    if (reply.type() != QDBusMessage::ReplyMessage || reply.arguments().isEmpty())
        return reply.errorMessage().isEmpty() ? tr("The daemon did not answer") : reply.errorMessage();
    auto entry = transferEntry(id, reply.arguments().first().toString());
    entry["name"] = name;
    setTransfer(id, entry);
    return {};
}

void Daemon::cancelTransfer(const QString &id) {
    const auto entry = m_transfers.value(id).toMap();
    if (entry.value("active").toBool())
        call("CancelTransfer", {entry["transferId"]});
}

QVariantMap Daemon::transferEntry(const QString &id, const QString &transferId) const {
    const auto entry = m_transfers.value(id).toMap();
    if (entry.value("transferId") == transferId)
        return entry;
    return {{"transferId", transferId}, {"name", QString()}, {"done", 0.0}, {"total", 0.0},
            {"active", true},           {"ok", false},       {"error", QString()}};
}

void Daemon::setTransfer(const QString &id, const QVariantMap &entry) {
    m_transfers[id] = entry;
    emit transfersChanged();
}

void Daemon::onTransferProgress(const QString &transferId, const QString &id, qulonglong done, qulonglong total) {
    auto entry = transferEntry(id, transferId);
    entry["done"] = double(done);
    entry["total"] = double(total);
    setTransfer(id, entry);
}

void Daemon::onTransferEnded(const QString &transferId, const QString &id, bool ok, const QString &error) {
    auto entry = transferEntry(id, transferId);
    entry["active"] = false;
    entry["ok"] = ok;
    entry["error"] = error;
    if (ok)
        entry["done"] = entry["total"];
    setTransfer(id, entry);
}
