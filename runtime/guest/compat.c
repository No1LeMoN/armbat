// Functions that bionic gained after the API 24 sysroot. A library built for
// API 26 or newer imports them directly, and the guest linker then refuses to
// load it ("cannot locate symbol").
//
// Loaded into the global symbol group before the application, like the other
// guest shims.

#include <stddef.h>
#include <sys/types.h>

struct sockaddr;

extern ssize_t sendto(int fd, const void* buffer, size_t length, int flags,
                      const struct sockaddr* address, int address_length);
extern void abort(void);

// Allocator tuning. The API 24 allocator takes none of it, and 0 is mallopt's
// documented "not applied" answer.
int mallopt(int parameter, int value) {
    (void)parameter;
    (void)value;
    return 0;
}

// Fortified sendto(): abort on an over-read, as bionic does.
ssize_t __sendto_chk(int fd, const void* buffer, size_t length, size_t buffer_size,
                     int flags, const struct sockaddr* address, int address_length) {
    if (length > buffer_size) {
        abort();
    }
    return sendto(fd, buffer, length, flags, address, address_length);
}

// Items are numbered as in bionic's <langinfo.h>, from CODESET = 1.
static const char* const kLangInfo[] = {
    "UTF-8",
    "%F %T %z",
    "%F",
    "%T",
    "%I:%M:%S %p",
    "AM",
    "PM",
    "Sunday",
    "Monday",
    "Tuesday",
    "Wednesday",
    "Thursday",
    "Friday",
    "Saturday",
    "Sun",
    "Mon",
    "Tue",
    "Wed",
    "Thu",
    "Fri",
    "Sat",
    "January",
    "February",
    "March",
    "April",
    "May",
    "June",
    "July",
    "August",
    "September",
    "October",
    "November",
    "December",
    "Jan",
    "Feb",
    "Mar",
    "Apr",
    "May",
    "Jun",
    "Jul",
    "Aug",
    "Sep",
    "Oct",
    "Nov",
    "Dec",
    "",
    "",
    "",
    "",
    "",
    ".",
    "",
    "^[yY]",
    "^[nN]",
    "",
};

char* nl_langinfo(int item) {
    const int count = (int)(sizeof kLangInfo / sizeof kLangInfo[0]);
    if (item < 1 || item > count) {
        return (char*)"";
    }
    return (char*)kLangInfo[item - 1];
}

char* nl_langinfo_l(int item, void* locale) {
    (void)locale;
    return nl_langinfo(item);
}
