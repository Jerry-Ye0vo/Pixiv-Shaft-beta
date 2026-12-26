#include <jni.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <string>

// Resolve every component without following symlinks. No file unlink or recursive fallback.
static bool removeEmpty(const std::string& path, jint anchor, jlong device, jlong inode) {
    if (path.empty() || path.front() != '/' || path.find('\0') != std::string::npos) return false;
    // Start at the OS-provided volume directory. Android may deny opening
    // its ancestors even when the app has full access below the mount.
    if (anchor < 1 || static_cast<size_t>(anchor) >= path.size() || path[anchor] != '/') return false;
    int parent = open(path.substr(0, anchor).c_str(), O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    size_t pos = anchor + 1;
    while (parent >= 0) {
        const auto end = path.find('/', pos);
        const auto name = path.substr(pos, end - pos);
        if (name.empty() || name == "." || name == "..") break;
        if (end == std::string::npos) {
            struct stat st{};
            const bool ok = fstatat(parent, name.c_str(), &st, AT_SYMLINK_NOFOLLOW) == 0 &&
                S_ISDIR(st.st_mode) && static_cast<jlong>(st.st_dev) == device &&
                static_cast<jlong>(st.st_ino) == inode &&
                unlinkat(parent, name.c_str(), AT_REMOVEDIR) == 0;
            close(parent);
            return ok;
        }
        const int next = openat(parent, name.c_str(), O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
        close(parent);
        parent = next;
        pos = end + 1;
    }
    if (parent >= 0) close(parent);
    return false;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ceui_pixiv_download_maintenance_EmptyDirectoryNative_remove(
        JNIEnv* env, jobject, jbyteArray bytes, jint anchor, jlong device, jlong inode) {
    std::string path(env->GetArrayLength(bytes), '\0');
    env->GetByteArrayRegion(bytes, 0, path.size(), reinterpret_cast<jbyte*>(path.data()));
    return !env->ExceptionCheck() && removeEmpty(path, anchor, device, inode);
}
