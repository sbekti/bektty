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
  AndroidConsole(int fd, JNIEnv* env, jobject bridge)
      : fd_(fd), env_(env), bridge_(bridge) {
    grid_ = env->GetMethodID(env->GetObjectClass(bridge), "windowGrid", "()J");
  }

  ~AndroidConsole() override { close(fd_); }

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

  et::ConsoleInputStatus readInput(const std::set<int>&, std::string* output) override {
    char bytes[8192];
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

extern "C" JNIEXPORT jint JNICALL
Java_com_bekti_bektty_session_EternalBridge_run(JNIEnv* env, jobject bridge, jint fd, jstring address,
    jint port, jstring identity, jstring credential, jstring initialCommand) {
  const auto console = std::make_shared<AndroidConsole>(fd, env, bridge);
  try {
    static std::once_flag init;
    std::call_once(init, [] {
      if (sodium_init() == -1) throw std::runtime_error("Cannot initialize encryption");
      el::Configurations conf;
      conf.setToDefault();
      conf.setGlobally(el::ConfigurationType::Enabled, "false");
      el::Loggers::setDefaultConfigurations(conf, true);
      el::Loggers::reconfigureAllLoggers(conf);
    });
    et::SocketEndpoint endpoint;
    endpoint.set_name(stringValue(env, address));
    endpoint.set_port(port);
    const auto command = stringValue(env, initialCommand);
    et::TerminalClient client(std::make_shared<et::TcpSocketHandler>(),
        std::make_shared<et::PipeSocketHandler>(), endpoint, stringValue(env, identity),
        stringValue(env, credential), console, false, "", "", false, "", 5, {},
        false, "");
    return client.run(command, false);
  } catch (...) {
    return -1;
  }
}
