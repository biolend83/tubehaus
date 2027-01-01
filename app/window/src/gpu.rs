//! The video drawn by the graphics card. Slint draws the window with OpenGL and says when it is about to: then the picture
//! due is taken as the decoder left it (brightness and colour differences apart; on Windows it doesn't even leave the card,
//! passage.rs, elsewhere and where that can't be it is uploaded), and a small program on the card turns
//! it into red, green and blue, scales it to the size it is shown at, presses HDR into an ordinary screen's range and does
//! what Picture is set to. It lands in a texture that Slint shows like any other picture.
//!
//! Without OpenGL 3 (or OpenGL ES 3), with Slint's software renderer, or for a kind of picture this doesn't know, the
//! processor does it (player.rs, `render_loop`), as it does with TUBEHAUS_NO_GPU set.
use std::ffi::{c_void, CStr};
use std::sync::atomic::{AtomicU64, AtomicU8, Ordering};
use std::time::Instant;

use glow::HasContext;
use slint::{ComponentHandle, GraphicsAPI, RenderingState};
use thplay::picture::PictureParams;
use thplay::planes::Planes;
use thplay::tonemap::Curve;

use crate::player::Source;
use crate::{AppWindow, Player};

/// How the last picture came to the window, for the statistics and the self-test.
static HOW: AtomicU8 = AtomicU8::new(0);
pub fn how() -> &'static str { ["processor", "card, by way of the memory", "card"][HOW.load(Ordering::Relaxed).min(2) as usize] }
/// The time it took to get a picture ready to be drawn (the last thousand together), in microseconds, how many, and the longest one.
static TOOK: [AtomicU64; 3] = [AtomicU64::new(0), AtomicU64::new(0), AtomicU64::new(0)];
pub fn took() -> [u64; 3] { [0, 1, 2].map(|i| TOOK[i].load(Ordering::Relaxed)) }

/// How a window's pictures reach the screen. Waiting for the screen each time holds up everything else this thread does, and
/// with two windows twice: Windows puts windows together by itself, without tearing. Only a window alone on the screen waits.
pub struct Pace { set: Option<unsafe extern "system" fn(i32) -> i32>, now: i32 }

impl Pace {
    pub fn new(get: &dyn Fn(&CStr) -> *const c_void) -> Pace {
        let p = if cfg!(windows) { get(c"wglSwapIntervalEXT") } else { std::ptr::null() };
        // (the address of a function of exactly this kind)
        let set = (!p.is_null()).then(|| unsafe { std::mem::transmute::<*const c_void, unsafe extern "system" fn(i32) -> i32>(p) });
        Pace { set, now: -1 }
    }
    pub fn keep(&mut self, alone: bool) {
        let want = alone as i32;
        if self.now == want { return; }
        self.now = want;
        if let Some(f) = self.set { unsafe { f(want) }; }
    }
}

/// The same for a window without a video.
pub fn pace(w: &slint::Window) {
    let mut pace: Option<Pace> = None;
    let _ = w.set_rendering_notifier(move |state, api| match state {
        RenderingState::RenderingSetup => if let GraphicsAPI::NativeOpenGL { get_proc_address, .. } = api { pace = Some(Pace::new(get_proc_address)); },
        RenderingState::BeforeRendering => if let Some(p) = pace.as_mut() { p.keep(false); },
        _ => {}
    });
}

const CORNERS: &str = r#"
out vec2 v_at;
void main() {
    // one triangle that covers everything
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    v_at = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"#;

const COLOURS: &str = r#"
in vec2 v_at;
out vec4 o_colour;
uniform sampler2D u_y;
uniform sampler2D u_u;
uniform sampler2D u_v;
uniform vec2 u_size;    // the brightness's pixels
uniform vec2 u_csize;   // the colour differences'
uniform vec2 u_ratio;   // the video's pixels to one drawn
uniform float u_scale;
uniform vec3 u_offset;
uniform mat3 u_matrix;
uniform int u_apart;    // the two differences in planes of their own (1), or everything in one (2)
uniform int u_hdr;      // 0 none, 1 PQ, 2 HLG
uniform int u_light;    // Lower processor use: the quickest scaling
uniform vec4 u_tone;    // brightness, contrast, 1 / gamma, saturation
uniform float u_sharp;

float luma(vec2 p) { return texture(u_y, p).r; }

// larger than the video: Catmull-Rom, in nine looks
float larger(vec2 p) {
    vec2 s = p * u_size;
    vec2 c = floor(s - 0.5) + 0.5;
    vec2 f = s - c;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w = w1 + w2;
    vec2 a = (c - 1.0) / u_size;
    vec2 b = (c + w2 / w) / u_size;
    vec2 d = (c + 2.0) / u_size;
    float r = (luma(vec2(a.x, a.y)) * w0.x + luma(vec2(b.x, a.y)) * w.x + luma(vec2(d.x, a.y)) * w3.x) * w0.y
            + (luma(vec2(a.x, b.y)) * w0.x + luma(vec2(b.x, b.y)) * w.x + luma(vec2(d.x, b.y)) * w3.x) * w.y
            + (luma(vec2(a.x, d.y)) * w0.x + luma(vec2(b.x, d.y)) * w.x + luma(vec2(d.x, d.y)) * w3.x) * w3.y;
    return clamp(r, 0.0, 1.0);
}

// smaller: the mean of what one drawn pixel covers
float smaller(vec2 p, float r) {
    int n = int(clamp(ceil(r - 0.01), 1.0, 4.0));
    float s = 0.0;
    for (int y = 0; y < n; y++) {
        for (int x = 0; x < n; x++) {
            s += luma(p + ((vec2(float(x), float(y)) + 0.5) / float(n) - 0.5) * u_ratio / u_size);
        }
    }
    return s / float(n * n);
}

float bright(vec2 p) {
    float r = max(u_ratio.x, u_ratio.y);
    if (u_light == 1 || abs(r - 1.0) < 0.002) return luma(p);
    return r < 1.0 ? larger(p) : smaller(p, r);
}

vec3 pq(vec3 e) {
    vec3 p = pow(max(e, vec3(0.0)), vec3(1.0 / 78.84375));
    return pow(max(p - 0.8359375, vec3(0.0)) / (18.8515625 - 18.6875 * p), vec3(1.0 / 0.1593017578125)) * (10000.0 / 203.0);
}

float hlg1(float e) { return e <= 0.5 ? e * e / 3.0 : (exp((e - 0.5599107) / 0.17883277) + 0.28466892) / 12.0; }

// as thplay's tonemap.rs, so both ways look the same
vec3 ordinary(vec3 e) {
    vec3 l;
    if (u_hdr == 1) {
        l = pq(e);
    } else {
        l = vec3(hlg1(max(e.r, 0.0)), hlg1(max(e.g, 0.0)), hlg1(max(e.b, 0.0)));
        l *= pow(max(dot(l, vec3(0.2627, 0.6780, 0.0593)), 1e-6), 0.2) * (1000.0 / 203.0);
    }
    l = max(vec3(dot(l, vec3(1.6605, -0.5876, -0.0728)), dot(l, vec3(-0.1246, 1.1329, -0.0083)), dot(l, vec3(-0.0182, -0.1006, 1.1187))), vec3(0.0));
    float m = max(l.r, max(l.g, l.b));
    float most = 1000.0 / 203.0;
    l = min(l * ((1.0 + m / (most * most)) / (1.0 + m)), vec3(1.0));
    return mix(1.055 * pow(l, vec3(1.0 / 2.4)) - 0.055, l * 12.92, vec3(lessThanEqual(l, vec3(0.0031308))));
}

void main() {
    float y = bright(v_at);
    if (u_sharp > 0.0) {
        vec2 d = u_ratio / u_size;
        float s = 0.0;
        for (int j = -1; j <= 1; j++) {
            for (int i = -1; i <= 1; i++) { s += luma(v_at + vec2(float(i), float(j)) * d); }
        }
        y += u_sharp * (y - s / 9.0);
    }
    // the differences lie on the left one of each two pixels
    vec2 c = vec2(v_at.x + 0.25 / u_csize.x, v_at.y);
    vec2 uv = u_apart == 2 ? texture(u_y, v_at).gb : u_apart == 1 ? vec2(texture(u_u, c).r, texture(u_v, c).r) : texture(u_u, c).rg;
    vec3 rgb = u_matrix * (vec3(y, uv) * u_scale - u_offset);
    if (u_hdr != 0) rgb = ordinary(clamp(rgb, 0.0, 1.0));
    rgb = pow(clamp((clamp(rgb, 0.0, 1.0) - 0.5) * u_tone.y + 0.5 + u_tone.x, 0.0, 1.0), vec3(u_tone.z));
    rgb = mix(vec3(dot(rgb, vec3(0.2126, 0.7152, 0.0722))), rgb, u_tone.w);
    o_colour = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
"#;

const NAMES: [&str; 15] = ["u_y", "u_u", "u_v", "u_size", "u_csize", "u_ratio", "u_scale", "u_offset", "u_matrix", "u_apart", "u_hdr", "u_light", "u_tone", "u_sharp", ""];

/// A plane on the card.
struct Sheet { t: glow::NativeTexture, w: i32, h: i32, deep: bool, samples: i32 }

/// What the window shows.
struct Shown { t: glow::NativeTexture, w: i32, h: i32 }

struct Art {
    gl: glow::Context,
    program: glow::NativeProgram,
    vao: glow::NativeVertexArray,
    fbo: glow::NativeFramebuffer,
    at: Vec<Option<glow::NativeUniformLocation>>,
    sheets: [Option<Sheet>; 3],
    shown: Option<Shown>,
    /// replaced, and free once the window shows the new one
    old: Vec<glow::NativeTexture>,
    /// two bytes a number (10 bits)
    deep: bool,
    most: i32,
    /// the picture's number that was drawn last, and the video it was of
    count: u64,
    serial: Option<u32>,
    pace: Pace,
    /// from the decoder's card to the window
    #[cfg(windows)]
    passage: Option<crate::passage::Passage>,
}

/// What Slint's renderer has set, to give it back untouched.
struct Kept {
    program: Option<glow::NativeProgram>,
    vao: Option<glow::NativeVertexArray>,
    draw: Option<glow::NativeFramebuffer>,
    read: Option<glow::NativeFramebuffer>,
    unpack: Option<glow::NativeBuffer>,
    unit: i32,
    textures: [Option<glow::NativeTexture>; 3],
    view: [i32; 4],
    mask: [bool; 4],
    on: [bool; 5],
    store: [i32; 4],
}

const SWITCHES: [u32; 5] = [glow::BLEND, glow::SCISSOR_TEST, glow::CULL_FACE, glow::DEPTH_TEST, glow::STENCIL_TEST];
const STORES: [u32; 4] = [glow::UNPACK_ALIGNMENT, glow::UNPACK_ROW_LENGTH, glow::UNPACK_SKIP_PIXELS, glow::UNPACK_SKIP_ROWS];

impl Kept {
    unsafe fn of(gl: &glow::Context) -> Kept { unsafe {
        let unit = gl.get_parameter_i32(glow::ACTIVE_TEXTURE);
        let mut view = [0; 4];
        gl.get_parameter_i32_slice(glow::VIEWPORT, &mut view);
        let textures = [0, 1, 2].map(|i| { gl.active_texture(glow::TEXTURE0 + i); gl.get_parameter_texture(glow::TEXTURE_BINDING_2D) });
        Kept {
            program: gl.get_parameter_program(glow::CURRENT_PROGRAM),
            vao: gl.get_parameter_vertex_array(glow::VERTEX_ARRAY_BINDING),
            draw: gl.get_parameter_framebuffer(glow::DRAW_FRAMEBUFFER_BINDING),
            read: gl.get_parameter_framebuffer(glow::READ_FRAMEBUFFER_BINDING),
            unpack: gl.get_parameter_buffer(glow::PIXEL_UNPACK_BUFFER_BINDING),
            unit, textures, view,
            mask: gl.get_parameter_bool_array::<4>(glow::COLOR_WRITEMASK),
            on: SWITCHES.map(|s| gl.is_enabled(s)),
            store: STORES.map(|s| gl.get_parameter_i32(s)),
        }
    } }

    unsafe fn back(self, gl: &glow::Context) { unsafe {
        for (i, t) in self.textures.into_iter().enumerate() {
            gl.active_texture(glow::TEXTURE0 + i as u32);
            gl.bind_texture(glow::TEXTURE_2D, t);
        }
        gl.active_texture(self.unit as u32);
        for (s, v) in STORES.into_iter().zip(self.store) { gl.pixel_store_i32(s, v); }
        gl.bind_buffer(glow::PIXEL_UNPACK_BUFFER, self.unpack);
        for (s, on) in SWITCHES.into_iter().zip(self.on) { if on { gl.enable(s); } else { gl.disable(s); } }
        let m = self.mask;
        gl.color_mask(m[0], m[1], m[2], m[3]);
        gl.bind_framebuffer(glow::DRAW_FRAMEBUFFER, self.draw);
        gl.bind_framebuffer(glow::READ_FRAMEBUFFER, self.read);
        gl.viewport(self.view[0], self.view[1], self.view[2], self.view[3]);
        gl.bind_vertex_array(self.vao);
        gl.use_program(self.program);
    } }
}

unsafe fn program(gl: &glow::Context, head: &str) -> Result<glow::NativeProgram, String> { unsafe {
    let p = gl.create_program()?;
    for (kind, body) in [(glow::VERTEX_SHADER, CORNERS), (glow::FRAGMENT_SHADER, COLOURS)] {
        let s = gl.create_shader(kind)?;
        gl.shader_source(s, &format!("{head}{body}"));
        gl.compile_shader(s);
        if !gl.get_shader_compile_status(s) {
            let why = gl.get_shader_info_log(s);
            gl.delete_shader(s);
            gl.delete_program(p);
            return Err(why);
        }
        gl.attach_shader(p, s);
        // (kept by the program for as long as it needs it)
        gl.delete_shader(s);
    }
    gl.link_program(p);
    if !gl.get_program_link_status(p) {
        let why = gl.get_program_info_log(p);
        gl.delete_program(p);
        return Err(why);
    }
    Ok(p)
} }

pub unsafe fn texture(gl: &glow::Context) -> Result<glow::NativeTexture, String> { unsafe {
    let t = gl.create_texture()?;
    gl.bind_texture(glow::TEXTURE_2D, Some(t));
    for (k, v) in [(glow::TEXTURE_MIN_FILTER, glow::LINEAR), (glow::TEXTURE_MAG_FILTER, glow::LINEAR), (glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE), (glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE)] {
        gl.tex_parameter_i32(glow::TEXTURE_2D, k, v as i32);
    }
    Ok(t)
} }

impl Art {
    unsafe fn new(gl: glow::Context, get: &dyn Fn(&CStr) -> *const c_void) -> Result<Art, String> { unsafe {
        let v = gl.version();
        let (major, minor, es) = (v.major, v.minor, v.is_embedded);
        if major < 3 { return Err(format!("OpenGL {major}.{minor} is too old")); }
        let head = if es { "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\n" }
            else if (major, minor) >= (3, 2) { "#version 150\n" } else { "#version 130\n" };
        let deep = !es || gl.supported_extensions().contains("GL_EXT_texture_norm16");
        let most = gl.get_parameter_i32(glow::MAX_TEXTURE_SIZE);
        let program = program(&gl, head)?;
        let vao = gl.create_vertex_array()?;
        let fbo = gl.create_framebuffer()?;
        let at = NAMES.iter().map(|n| if n.is_empty() { None } else { gl.get_uniform_location(program, n) }).collect();
        #[cfg(windows)]
        let passage = if std::env::var_os("TUBEHAUS_COPY").is_some() { None } else { crate::passage::Passage::new(get) };
        #[cfg(windows)]
        thplay::planes::set_stays(passage.is_some());
        let pace = Pace::new(get);
        crate::bridge::note(&format!("graphics card: OpenGL {major}.{minor}{}, {}", if es { " ES" } else { "" }, gl.get_parameter_string(glow::RENDERER)));
        Ok(Art { gl, program, vao, fbo, at, sheets: [None, None, None], shown: None, old: vec![], deep, most, count: 0, serial: None, pace,
            #[cfg(windows)] passage })
    } }

    fn u(&self, name: &str) -> Option<&glow::NativeUniformLocation> { NAMES.iter().position(|n| *n == name).and_then(|i| self.at[i].as_ref()) }

    unsafe fn upload(&mut self, p: &Planes) -> Result<(), String> { unsafe {
        let gl = &self.gl;
        gl.bind_buffer(glow::PIXEL_UNPACK_BUFFER, None);
        gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 1);
        gl.pixel_store_i32(glow::UNPACK_SKIP_PIXELS, 0);
        gl.pixel_store_i32(glow::UNPACK_SKIP_ROWS, 0);
        for (i, x) in p.planes.iter().enumerate().take(p.count) {
            gl.active_texture(glow::TEXTURE0 + i as u32);
            let (inner, format) = match (p.deep, x.samples) {
                (false, 1) => (glow::R8, glow::RED),
                (false, _) => (glow::RG8, glow::RG),
                (true, 1) => (glow::R16, glow::RED),
                (true, _) => (glow::RG16, glow::RG),
            };
            let kind = if p.deep { glow::UNSIGNED_SHORT } else { glow::UNSIGNED_BYTE };
            let fits = self.sheets[i].as_ref().is_some_and(|s| (s.w, s.h, s.deep, s.samples) == (x.w, x.h, p.deep, x.samples));
            if fits {
                gl.bind_texture(glow::TEXTURE_2D, self.sheets[i].as_ref().map(|s| s.t));
            } else {
                if let Some(s) = self.sheets[i].take() { gl.delete_texture(s.t); }
                let t = texture(gl)?;
                gl.tex_image_2d(glow::TEXTURE_2D, 0, inner as i32, x.w, x.h, 0, format, kind, glow::PixelUnpackData::Slice(None));
                self.sheets[i] = Some(Sheet { t, w: x.w, h: x.h, deep: p.deep, samples: x.samples });
            }
            let pixel = x.samples as usize * if p.deep { 2 } else { 1 };
            gl.pixel_store_i32(glow::UNPACK_ROW_LENGTH, (x.stride / pixel) as i32);
            // (the last row ends where its pixels do)
            let bytes = std::slice::from_raw_parts(x.data, x.stride * (x.h as usize - 1) + x.w as usize * pixel);
            gl.tex_sub_image_2d(glow::TEXTURE_2D, 0, 0, 0, x.w, x.h, format, kind, glow::PixelUnpackData::Slice(Some(bytes)));
        }
        Ok(())
    } }

    /// draws [p] at [w]x[h]; true when what the window shows is another texture than before
    unsafe fn draw(&mut self, p: &Planes, look: PictureParams, light: bool, w: i32, h: i32, new: bool) -> Result<bool, String> { unsafe {
        match &p.card {
            #[cfg(windows)]
            Some(c) => if new { self.passage.as_mut().ok_or("no way from the decoder")?.bring(&self.gl, p, c)?; },
            #[cfg(not(windows))]
            Some(_) => return Err("no way from the decoder".into()),
            None => if new { self.upload(p)?; },
        }
        let fits = self.shown.as_ref().is_some_and(|s| (s.w, s.h) == (w, h));
        if !fits {
            self.gl.active_texture(glow::TEXTURE0);
            let t = texture(&self.gl)?;
            self.gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA8 as i32, w, h, 0, glow::RGBA, glow::UNSIGNED_BYTE, glow::PixelUnpackData::Slice(None));
            if let Some(s) = self.shown.replace(Shown { t, w, h }) { self.old.push(s.t); }
        }
        let gl = &self.gl;
        gl.bind_framebuffer(glow::FRAMEBUFFER, Some(self.fbo));
        gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, self.shown.as_ref().map(|s| s.t), 0);
        if !fits && gl.check_framebuffer_status(glow::FRAMEBUFFER) != glow::FRAMEBUFFER_COMPLETE { return Err("no place to draw".into()); }
        for s in SWITCHES { gl.disable(s); }
        gl.color_mask(true, true, true, true);
        gl.viewport(0, 0, w, h);
        gl.use_program(Some(self.program));
        gl.bind_vertex_array(Some(self.vao));
        for i in 0..3 {
            gl.active_texture(glow::TEXTURE0 + i as u32);
            gl.bind_texture(glow::TEXTURE_2D, self.sheets[i].as_ref().filter(|_| i < p.count && p.card.is_none()).map(|s| s.t));
            gl.uniform_1_i32(self.at[i].as_ref(), i as i32);
        }
        gl.uniform_2_f32(self.u("u_size"), p.w as f32, p.h as f32);
        gl.uniform_2_f32(self.u("u_csize"), p.planes[1].w as f32, p.planes[1].h as f32);
        gl.uniform_2_f32(self.u("u_ratio"), p.w as f32 / w as f32, p.h as f32 / h as f32);
        let c = &p.colour;
        gl.uniform_1_f32(self.u("u_scale"), c.scale);
        gl.uniform_3_f32(self.u("u_offset"), c.offset[0], c.offset[1], c.offset[2]);
        gl.uniform_matrix_3_f32_slice(self.u("u_matrix"), false, &c.matrix);
        gl.uniform_1_i32(self.u("u_apart"), if p.card.is_some() { 2 } else { (p.count == 3) as i32 });
        gl.uniform_1_i32(self.u("u_hdr"), match p.hdr { None => 0, Some(Curve::Pq) => 1, Some(Curve::Hlg) => 2 });
        gl.uniform_1_i32(self.u("u_light"), light as i32);
        // the ranges of thplay's picture.rs
        gl.uniform_4_f32(self.u("u_tone"), look.brightness as f32 / 100.0 * 0.3, 1.0 + look.contrast as f32 / 100.0 * 0.6, 2f32.powf(-look.gamma as f32 / 100.0), 1.0 + look.saturation as f32 / 100.0);
        gl.uniform_1_f32(self.u("u_sharp"), look.sharpness as f32 / 100.0 * 1.5);
        #[cfg(windows)]
        if p.card.is_some() {
            self.passage.as_ref().ok_or("no way from the decoder")?.with(|t| {
                gl.active_texture(glow::TEXTURE0);
                gl.bind_texture(glow::TEXTURE_2D, Some(t));
                gl.draw_arrays(glow::TRIANGLES, 0, 3);
                gl.bind_texture(glow::TEXTURE_2D, None);
            })?;
            return Ok(!fits);
        }
        gl.draw_arrays(glow::TRIANGLES, 0, 3);
        Ok(!fits)
    } }

    /// the window is about to be drawn
    fn before(&mut self, src: &Source, w: &AppWindow) {
        for t in self.old.drain(..) { unsafe { self.gl.delete_texture(t) } }
        self.pace.keep(w.window().is_fullscreen());
        if !src.begin() { return; }
        // (the view as it is now: a window made larger shows its picture as large at once)
        let (vw, vh, fit) = crate::watch::view_of(w);
        src.view(vw, vh, fit);
        let began = Instant::now();
        let serial = src.serial();
        let forced = src.forced();
        let done = src.picture(|p, look, count| {
            let Some(p) = p.filter(|p| (self.deep || !p.deep || p.card.is_some()) && p.w <= self.most && p.h <= self.most) else { return Err("a kind of picture for the processor".to_string()) };
            let Some((ow, oh)) = src.fitted(p.dar) else { return Ok(None) };
            let (ow, oh) = (ow.min(self.most), oh.min(self.most));
            let (new, other) = (count != self.count || self.serial != Some(serial), self.serial != Some(serial));
            if !new && !forced && self.shown.as_ref().is_some_and(|s| (s.w, s.h) == (ow, oh)) { return Ok(None); }
            let kept = unsafe { Kept::of(&self.gl) };
            let r = unsafe { self.draw(p, look, src.light(), ow, oh, new) };
            unsafe { kept.back(&self.gl) };
            let changed = match r {
                Ok(x) => x,
                // it comes by way of the memory from now on: this one too, the next time the window is drawn
                Err(e) if p.card.is_some() => {
                    crate::bridge::note(&format!("graphics card: {e}; copied instead"));
                    thplay::planes::set_stays(false);
                    self.serial = None;
                    src.again();
                    return Ok(None);
                }
                Err(e) => return Err(e),
            };
            if new { crate::player::SHOWN.fetch_add(1, Ordering::Relaxed); }
            HOW.store(if p.card.is_some() { 2 } else { 1 }, Ordering::Relaxed);
            if TOOK[1].fetch_add(1, Ordering::Relaxed) >= 1000 { for t in &TOOK { t.store(0, Ordering::Relaxed); } }
            let us = began.elapsed().as_micros() as u64;
            TOOK[0].fetch_add(us, Ordering::Relaxed);
            TOOK[2].fetch_max(us, Ordering::Relaxed);
            (self.count, self.serial) = (count, Some(serial));
            Ok(Some(changed || other))
        });
        match done {
            Some(Ok(Some(true))) => if let Some(s) = &self.shown {
                let image = unsafe { slint::BorrowedOpenGLTextureBuilder::new_gl_2d_rgba_texture(s.t.0, [s.w as u32, s.h as u32].into()).build() };
                let p = w.global::<Player>();
                p.set_picture(image);
                p.set_has_picture(true);
            },
            Some(Err(e)) => { crate::bridge::note(&format!("graphics card: {e}")); src.not_this(); }
            _ => {}
        }
    }

    fn end(mut self) {
        #[cfg(windows)]
        if let Some(mut p) = self.passage.take() { thplay::planes::set_stays(false); unsafe { p.end(&self.gl) }; }
        #[cfg(not(windows))]
        let _ = &mut self;
        let gl = &self.gl;
        unsafe {
            for t in self.old.iter().copied().chain(self.sheets.iter().flatten().map(|s| s.t)).chain(self.shown.iter().map(|s| s.t)) { gl.delete_texture(t); }
            gl.delete_framebuffer(self.fbo);
            gl.delete_vertex_array(self.vao);
            gl.delete_program(self.program);
        }
    }
}

/// From now on the card draws [src]'s pictures into [w], where it can.
pub fn attach(w: &AppWindow, src: Source) {
    if std::env::var_os("TUBEHAUS_NO_GPU").is_some() { return; }
    let weak = w.as_weak();
    let mut art: Option<Art> = None;
    let mut drawing: Option<crate::still::Took> = None;
    let r = w.window().set_rendering_notifier(move |state, api| match state {
        RenderingState::RenderingSetup => {
            // a window shown again has a new context: the texture of the one before is gone
            if let Some(w) = weak.upgrade() { w.global::<Player>().set_picture(slint::Image::default()); }
            let GraphicsAPI::NativeOpenGL { get_proc_address, .. } = api else { return };
            let gl = unsafe { glow::Context::from_loader_function_cstr(|name| get_proc_address(name)) };
            match unsafe { Art::new(gl, get_proc_address) } {
                Ok(a) => { art = Some(a); src.card(true); }
                Err(e) => { crate::bridge::note(&format!("graphics card: {e}")); src.card(false); }
            }
        }
        RenderingState::BeforeRendering => {
            if let (Some(a), Some(w)) = (art.as_mut(), weak.upgrade()) { let _t = crate::still::Took::by("the video's picture"); a.before(&src, &w); }
            drawing = Some(crate::still::Took::by("drawing the window"));
        }
        RenderingState::AfterRendering => { drawing = None; src.end(); }
        RenderingState::RenderingTeardown => if let Some(a) = art.take() {
            a.end();
            src.away();
        },
        _ => {}
    });
    if let Err(e) = r { crate::bridge::note(&format!("graphics card: {e}")); }
}
