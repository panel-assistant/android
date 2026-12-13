// Relays on reviewed Electron/Zhicai boards (SMT1019 / ZX-SMT156 indices 3=IN1, 2=IN2; digital
// IO-1/IO-2 on 0/1; ZX-SMT97T indices 4/5), switched through the vendor kernel's /dev/gpio_control.
// The argument is a pointer to an int holding the GPIO index. Write: cmd 0x40000000 | value (0 or 1).
// Read: cmd 0x80000000. Across vendor kernel builds, two read-back conventions are reported:
//   (A) ioctl returns the level directly (0 or 1) and leaves *arg equal to the input index;
//   (B) ioctl returns 0 and writes the level (0 or 1) back through *arg.
// For every relay index (gpio >= 2), the two conventions are disjoint and decoded unambiguously.
// The node is world read-write on the panels that have it, so no root or helper is needed.
// No vendor library is bundled or loaded.
#include <errno.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <unistd.h>
#ifndef HAPANELD_GPIO_CONTROL_HOST_TEST
#include <jni.h>
#endif

#define GPIO_CONTROL_NODE "/dev/gpio_control"
#define GPIO_CONTROL_WRITE 0x40000000UL
#define GPIO_CONTROL_READ 0x80000000UL

#ifdef HAPANELD_GPIO_CONTROL_HOST_TEST
int gpio_control_decode_read(int gpio, int result, int arg_after, int failure) {
#else
static int gpio_control_decode_read(int gpio, int result, int arg_after, int failure) {
#endif
    if (result < 0) return failure > 0 ? -failure : -EIO;
    if (arg_after != gpio) {
        // Kernel wrote back through *arg: require ioctl success (0) and a binary level (0 or 1).
        if (result == 0 && (arg_after == 0 || arg_after == 1)) return arg_after;
        return -EPROTO;
    }
    // *arg stayed unchanged: kernel returned the level as the ioctl return value (0 or 1).
    // Note: for gpio == 0 with (result=0, arg_after=0) both conventions agree on 0; for every
    // relay index (gpio >= 2), *arg == gpio cannot equal 0 or 1 so A and B never overlap.
    if (result == 0 || result == 1) return result;
    return -EPROTO;
}

#ifndef HAPANELD_GPIO_CONTROL_HOST_TEST
static int gpio_control_write_ioctl(unsigned long cmd, int gpio) {
    int fd = open(GPIO_CONTROL_NODE, O_RDWR | O_CLOEXEC);
    if (fd < 0) return -errno;
    int arg = gpio;
    int result = ioctl(fd, cmd, &arg);
    int failure = errno;
    close(fd);
    return result < 0 ? -failure : result;
}

static int gpio_control_read_ioctl(int gpio) {
    int fd = open(GPIO_CONTROL_NODE, O_RDWR | O_CLOEXEC);
    if (fd < 0) return -errno;
    int arg = gpio;
    int result = ioctl(fd, GPIO_CONTROL_READ, &arg);
    int failure = errno;
    close(fd);
    return gpio_control_decode_read(gpio, result, arg, failure);
}

JNIEXPORT jboolean JNICALL
Java_io_panelassistant_android_hardware_NativeGpioControl_nativeProbe(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return access(GPIO_CONTROL_NODE, R_OK | W_OK) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_io_panelassistant_android_hardware_NativeGpioControl_nativeWrite(JNIEnv *env, jobject thiz, jint gpio, jboolean on) {
    (void)env; (void)thiz;
    if (gpio < 0 || gpio > 255) return -EINVAL;
    return gpio_control_write_ioctl(GPIO_CONTROL_WRITE | (on ? 1UL : 0UL), gpio);
}

JNIEXPORT jint JNICALL
Java_io_panelassistant_android_hardware_NativeGpioControl_nativeRead(JNIEnv *env, jobject thiz, jint gpio) {
    (void)env; (void)thiz;
    if (gpio < 0 || gpio > 255) return -EINVAL;
    return gpio_control_read_ioctl(gpio);
}
#endif
