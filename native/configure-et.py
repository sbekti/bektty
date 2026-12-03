from pathlib import Path
import sys

source = Path(sys.argv[1])
cmake = source / "CMakeLists.txt"
text = cmake.read_text()
if "add_library(terminal-et" not in text:
    text = text.replace("set(CORE_LIBRARIES OpenSSL::SSL ZLIB::ZLIB util)", "set(CORE_LIBRARIES OpenSSL::SSL OpenSSL::Crypto ZLIB::ZLIB)")
    text = text.replace("target_compile_options(${TARGET_NAME} PRIVATE -Werror)", "target_compile_options(${TARGET_NAME} PRIVATE -Wno-error)")
    text += """
add_library(terminal-et SHARED /project/native/et-jni.cpp)
target_link_libraries(terminal-et PRIVATE TerminalCommon et-lib ${PROTOBUF_LIBS}
    ${sodium_LIBRARY_RELEASE} ${CORE_LIBRARIES} log)
add_dependencies(terminal-et generated-code)
"""
    cmake.write_text(text)

platform = source / "src/base/PlatformUtilsUnix.cpp"
text = platform.read_text()
text = text.replace(
    "string GetTempDirectory() { return _PATH_TMP; }",
    'string GetTempDirectory() {\n'
    '#ifdef __ANDROID__\n'
    '  const char* path = getenv("TMPDIR");\n'
    '  return path && *path ? path : "/data/local/tmp";\n'
    '#else\n'
    '  return _PATH_TMP;\n'
    '#endif\n'
    '}',
)
if text != platform.read_text():
    platform.write_text(text)

client = source / "src/terminal/TerminalClient.cpp"
text = client.read_text()
logging = ('    TelemetryService::get()->logToDatadog("Connection Established",\n'
           '                                          el::Level::Info, __FILE__, __LINE__);')
if logging in text and "#ifndef NO_TELEMETRY\n" + logging not in text:
    client.write_text(text.replace(logging, "#ifndef NO_TELEMETRY\n" + logging + "\n#endif"))
