//! Threads that mustn't wait their turn: the one that feeds the sound device, and the decoders. On a busy computer an
//! ordinary thread can be left standing for longer than the device has sound for, and that is heard.

#[cfg(windows)]
mod win {
    use std::ffi::{c_char, c_void};

    #[link(name = "kernel32")]
    extern "system" {
        fn GetCurrentThread() -> *mut c_void;
        fn GetCurrentProcess() -> *mut c_void;
        fn SetThreadPriority(thread: *mut c_void, priority: i32) -> i32;
        fn LoadLibraryA(name: *const c_char) -> *mut c_void;
        fn GetProcAddress(module: *mut c_void, name: *const c_char) -> *mut c_void;
    }

    pub fn set(priority: i32) { unsafe { SetThreadPriority(GetCurrentThread(), priority) }; }

    /// as the system's own sound programs run
    pub fn sound() {
        set(15);
        type Set = unsafe extern "system" fn(*const u16, *mut u32) -> *mut c_void;
        unsafe {
            let lib = LoadLibraryA(c"avrt.dll".as_ptr());
            if lib.is_null() { return; }
            let f = GetProcAddress(lib, c"AvSetMmThreadCharacteristicsW".as_ptr());
            if f.is_null() { return; }
            let name: Vec<u16> = "Pro Audio\0".encode_utf16().collect();
            let mut task = 0u32;
            std::mem::transmute::<*mut c_void, Set>(f)(name.as_ptr(), &mut task);
        }
    }

    /// Windows slows down programs whose window isn't seen, and lets their timers run late.
    pub fn never_slowed() {
        #[repr(C)]
        struct Throttling { version: u32, control: u32, state: u32 }
        type Set = unsafe extern "system" fn(*mut c_void, i32, *const Throttling, u32) -> i32;
        // (the speed, and the timers)
        let t = Throttling { version: 1, control: 1 | 4, state: 0 };
        unsafe {
            let lib = LoadLibraryA(c"kernel32.dll".as_ptr());
            let f = if lib.is_null() { lib } else { GetProcAddress(lib, c"SetProcessInformation".as_ptr()) };
            if f.is_null() { return; }
            std::mem::transmute::<*mut c_void, Set>(f)(GetCurrentProcess(), 4, &t, std::mem::size_of::<Throttling>() as u32);
        }
    }
}

/// this thread hands the device its sound (cpal means to do this itself, but gives the system a number where it wants a
/// handle, so nothing came of it)
pub fn sound() {
    #[cfg(windows)]
    win::sound();
}

/// this thread decodes sound
pub fn high() {
    #[cfg(windows)]
    win::set(2);
}

/// this thread decodes pictures, or reads
pub fn above() {
    #[cfg(windows)]
    win::set(1);
}

/// the program goes on at full speed while it can't be seen
pub fn never_slowed() {
    #[cfg(windows)]
    win::never_slowed();
}
