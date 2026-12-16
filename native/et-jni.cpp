#include <jni.h>
#include <cerrno>
#include <mutex>
#include <sys/socket.h>
#include <unistd.h>

#include "TerminalClient.hpp"
#include "TcpSocketHandler.hpp"
#include "PipeSocketHandler.hpp"

INITIALIZE_EASYLOGGINGPP

namespace {
class AndroidConsole final : public et::Console {
 public:
  AndroidConsole(int fd, int wake, JNIEnv* env, jobject bridge)
      : fd_(fd), wake_(wake), env_(env), bridge_(bridge) {
    grid_ = env->GetMethodID(env->GetObjectClass(bridge), "windowGrid", "()J");
  }

  ~AndroidConsole() override {
    close(fd_);
    close(wake_);
  }

  std::optional<et::TerminalInfo> getTerminalInfo() override {
    const auto value = static_cast<uint64_t>(env_->CallLongMethod(bridge_, grid_));
    et::TerminalInfo result;
    result.set_column(static_cast<int>(value >> 32));
    result.set_row(static_cast<int>(value & 0xffffffffu));
    return result;
  }

  void setup() override {}
  void teardown() override {}
  int getFd() override { return fd_; }

  // The app writes to wake_ after a resize, so the client reads the new size at once.
  std::vector<int> getInputPollFds() override { return {fd_, wake_}; }

  et::ConsoleInputStatus readInput(const std::set<int>& ready, std::string* output) override {
    char bytes[8192];
    if (ready.count(wake_) != 0) recv(wake_, bytes, sizeof(bytes), MSG_DONTWAIT);
    const auto count = recv(fd_, bytes, sizeof(bytes), MSG_DONTWAIT);
    if (count > 0) {
      output->append(bytes, static_cast<size_t>(count));
      return et::ConsoleInputStatus::DATA;
    }
    if (count < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
      return et::ConsoleInputStatus::NONE;
    }
    return et::ConsoleInputStatus::FAILED;
  }

  size_t writeSome(const std::string& output) override {
    const auto count = send(fd_, output.data(), output.size(), MSG_DONTWAIT | MSG_NOSIGNAL);
    if (count >= 0) return static_cast<size_t>(count);
    if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) return 0;
    throw std::runtime_error("Android terminal channel closed");
  }

 private:
  const int fd_;
  const int wake_;
  JNIEnv* const env_;
  const jobject bridge_;
  jmethodID grid_;
};

std::string stringValue(JNIEnv* env, jstring value) {
  const char* chars = env->GetStringUTFChars(value, nullptr);
  if (!chars) throw std::runtime_error("Cannot read Eternal Terminal parameters");
  std::string result(chars);
  env->ReleaseStringUTFChars(value, chars);
  return result;
}
}  // namespace

static void initialize() {
  static std::once_flag init;
  std::call_once(init, [] {
    if (sodium_init() == -1) throw std::runtime_error("Cannot initialize encryption");
    el::Configurations conf;
    conf.setToDefault();
    conf.setGlobally(el::ConfigurationType::Enabled, "false");
    el::Loggers::setDefaultConfigurations(conf, true);
    el::Loggers::reconfigureAllLoggers(conf);
  });
}

static et::SocketEndpoint endpointOf(JNIEnv* env, jstring address, jint port) {
  et::SocketEndpoint endpoint;
  endpoint.set_name(stringValue(env, address));
  endpoint.set_port(port);
  return endpoint;
}

// Never blocks: a full socket already holds a wake the client hasn't read.
extern "C" JNIEXPORT void JNICALL
Java_com_bekti_bektty_session_EternalBridge_wake(JNIEnv*, jobject, jint fd) {
  const char byte = 0;
  send(fd, &byte, 1, MSG_DONTWAIT | MSG_NOSIGNAL);
}

// Returned when the server no longer has the session, so the app starts a new one.
constexpr jint INVALID_SESSION = -2;

extern "C" JNIEXPORT jint JNICALL
Java_com_bekti_bektty_session_EternalBridge_run(JNIEnv* env, jobject bridge, jint fd, jint wake, jstring address,
    jint port, jstring identity, jstring credential, jstring initialCommand, jboolean resume,
    jint disconnectTimeoutMinutes) {
  const auto console = std::make_shared<AndroidConsole>(fd, wake, env, bridge);
  try {
    initialize();
    // Resuming a session started by an earlier run of the app, as `et --attach` does.
    et::TerminalClient client(std::make_shared<et::TcpSocketHandler>(),
        std::make_shared<et::PipeSocketHandler>(), endpointOf(env, address, port),
        stringValue(env, identity), stringValue(env, credential), console, false, "", "", false, "", 5, {},
        false, "", {}, "", 3, resume == JNI_TRUE, {}, {},
        disconnectTimeoutMinutes >= 0 ? std::optional<int>(disconnectTimeoutMinutes) : std::nullopt);
    env->CallVoidMethod(bridge, env->GetMethodID(env->GetObjectClass(bridge), "connected", "()V"));
    return client.run(resume == JNI_TRUE ? "" : stringValue(env, initialCommand), false);
  } catch (const std::runtime_error& error) {
    return std::string(error.what()) == et::TerminalClient::INVALID_SESSION_CONNECT_ERROR ? INVALID_SESSION : -1;
  } catch (...) {
    return -1;
  }
}

// Ends a session on the server, as `et --kill` does. Returns true when the server confirms.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_bekti_bektty_session_EternalBridge_00024Companion_kill(JNIEnv* env, jobject, jstring address,
    jint port, jstring identity, jstring credential) {
  try {
    initialize();
    et::TerminalClient client(std::make_shared<et::TcpSocketHandler>(),
        std::make_shared<et::PipeSocketHandler>(), endpointOf(env, address, port),
        stringValue(env, identity), stringValue(env, credential), nullptr, false, "", "", false, "", 5, {},
        false, "", {}, "", 3, true);
    return client.killSession(15) ? JNI_TRUE : JNI_FALSE;
  } catch (...) {
    return JNI_FALSE;
  }
}
