//! Windows: a picture from the card that decoded it to the window that shows it, without leaving the card. The decoder is
//! Direct3D's and the window is OpenGL's; drivers let OpenGL use a Direct3D texture (WGL_NV_DX_interop2: Intel, NVIDIA and
//! AMD have it). The decoder's own textures can't be handed over, so a small program on the card first lays brightness and
//! colours together into one that can: a few hundredths of what copying to the computer's memory and back takes.
use std::ffi::{c_void, CStr};

use glow::HasContext;
use thplay::planes::{OnCard, Planes};
use windows::core::{s, Interface, PCSTR};
use windows::Win32::Graphics::Direct3D::Fxc::D3DCompile;
use windows::Win32::Graphics::Direct3D::{ID3DBlob, D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST, D3D11_SRV_DIMENSION_TEXTURE2D};
use windows::Win32::Graphics::Direct3D11::*;
use windows::Win32::Graphics::Dxgi::Common::*;

const TOGETHER: &str = r#"
Texture2D<float> bright : register(t0);
Texture2D<float2> colours : register(t1);
SamplerState soft : register(s0);
cbuffer Numbers : register(b0) { float scale; float left; float2 none; };
struct Spot { float4 p : SV_Position; float2 at : TEXCOORD0; };
Spot corners(uint i : SV_VertexID) {
    Spot o;
    o.at = float2((i << 1) & 2, i & 2);
    o.p = float4(o.at.x * 2 - 1, 1 - o.at.y * 2, 0, 1);
    return o;
}
// (the colours lie on the left one of each two pixels)
float4 both(Spot v) : SV_Target {
    return float4(bright.Load(int3(v.p.xy, 0)), colours.SampleLevel(soft, float2(v.at.x + left, v.at.y), 0), 1) * float4(scale, scale, scale, 1);
}
"#;

type Handle = *mut c_void;

/// WGL_NV_DX_interop2
struct Ways {
    open: unsafe extern "system" fn(Handle) -> Handle,
    close: unsafe extern "system" fn(Handle) -> i32,
    tie: unsafe extern "system" fn(Handle, Handle, u32, u32, u32) -> Handle,
    untie: unsafe extern "system" fn(Handle, Handle) -> i32,
    take: unsafe extern "system" fn(Handle, i32, *mut Handle) -> i32,
    give: unsafe extern "system" fn(Handle, i32, *mut Handle) -> i32,
}

/// One card, as both know it.
struct Room {
    raw: Handle,
    context: ID3D11DeviceContext,
    device: ID3D11Device,
    corners: ID3D11VertexShader,
    both: ID3D11PixelShader,
    soft: ID3D11SamplerState,
    gl: Handle,
}

/// What pictures of one size pass through.
struct Sheet {
    w: i32,
    h: i32,
    deep: bool,
    /// the decoder's picture, where a program can read it
    from: ID3D11Texture2D,
    reads: [Option<ID3D11ShaderResourceView>; 2],
    to: Option<ID3D11RenderTargetView>,
    numbers: Option<ID3D11Buffer>,
    name: glow::NativeTexture,
    tie: Handle,
    _to: ID3D11Texture2D,
}

pub struct Passage { ways: Ways, room: Option<Room>, sheet: Option<Sheet> }

fn said<T>(r: windows::core::Result<T>, what: &str) -> Result<T, String> { r.map_err(|e| format!("{what}: {e}")) }
fn there<T>(x: Option<T>, what: &str) -> Result<T, String> { x.ok_or_else(|| format!("{what}: nothing")) }

unsafe fn compiled(name: PCSTR, kind: PCSTR) -> Result<ID3DBlob, String> {
    let mut code: Option<ID3DBlob> = None;
    said(unsafe { D3DCompile(TOGETHER.as_ptr().cast(), TOGETHER.len(), PCSTR::null(), None, None, name, kind, 0, 0, &mut code, None) }, "program")?;
    there(code, "program")
}

unsafe fn bytes(b: &ID3DBlob) -> Vec<u8> { unsafe { std::slice::from_raw_parts(b.GetBufferPointer().cast::<u8>(), b.GetBufferSize()).to_vec() } }

/// The two parts of it, made for the card: once, and before the first video is there, so that one doesn't wait for them.
fn programs() -> &'static Result<[Vec<u8>; 2], String> {
    static MADE: std::sync::OnceLock<Result<[Vec<u8>; 2], String>> = std::sync::OnceLock::new();
    MADE.get_or_init(|| unsafe { Ok([bytes(&compiled(s!("corners"), s!("vs_4_0"))?), bytes(&compiled(s!("both"), s!("ps_4_0"))?)]) })
}

impl Room {
    unsafe fn new(ways: &Ways, c: &OnCard) -> Result<Room, String> { unsafe {
        let device = there(ID3D11Device::from_raw_borrowed(&c.device), "device")?.clone();
        let context = there(ID3D11DeviceContext::from_raw_borrowed(&c.context), "context")?.clone();
        let (mut corners, mut both, mut soft) = (None, None, None);
        let [one, two] = programs().as_ref().map_err(String::clone)?;
        said(device.CreateVertexShader(one, None, Some(&mut corners)), "corners")?;
        said(device.CreatePixelShader(two, None, Some(&mut both)), "both")?;
        let d = D3D11_SAMPLER_DESC {
            Filter: D3D11_FILTER_MIN_MAG_MIP_LINEAR, AddressU: D3D11_TEXTURE_ADDRESS_CLAMP, AddressV: D3D11_TEXTURE_ADDRESS_CLAMP, AddressW: D3D11_TEXTURE_ADDRESS_CLAMP,
            MaxAnisotropy: 1, ComparisonFunc: D3D11_COMPARISON_NEVER, MaxLOD: f32::MAX, ..Default::default()
        };
        said(device.CreateSamplerState(&d, Some(&mut soft)), "sampler")?;
        let gl = (ways.open)(c.device);
        // (the window is drawn by another card than the one that decodes)
        if gl.is_null() { return Err("the window can't use the decoder's card".into()); }
        Ok(Room { raw: c.device, context, device, corners: there(corners, "corners")?, both: there(both, "both")?, soft: there(soft, "sampler")?, gl })
    } }

    unsafe fn texture(&self, w: u32, h: u32, format: DXGI_FORMAT, uses: D3D11_BIND_FLAG) -> Result<ID3D11Texture2D, String> {
        let d = D3D11_TEXTURE2D_DESC {
            Width: w, Height: h, MipLevels: 1, ArraySize: 1, Format: format, SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
            Usage: D3D11_USAGE_DEFAULT, BindFlags: uses.0 as u32, CPUAccessFlags: 0, MiscFlags: 0,
        };
        let mut t = None;
        said(unsafe { self.device.CreateTexture2D(&d, None, Some(&mut t)) }, "texture")?;
        there(t, "texture")
    }

    unsafe fn sheet(&self, ways: &Ways, gl: &glow::Context, p: &Planes, c: &OnCard) -> Result<Sheet, String> { unsafe {
        // (the decoder's pictures have an even number of pixels)
        let (w, h) = ((p.w + p.w % 2) as u32, (p.h + p.h % 2) as u32);
        let (kind, one, two, out) = if p.deep { (DXGI_FORMAT_P010, DXGI_FORMAT_R16_UNORM, DXGI_FORMAT_R16G16_UNORM, DXGI_FORMAT_R10G10B10A2_UNORM) }
            else { (DXGI_FORMAT_NV12, DXGI_FORMAT_R8_UNORM, DXGI_FORMAT_R8G8_UNORM, DXGI_FORMAT_R8G8B8A8_UNORM) };
        let from = self.texture(w, h, kind, D3D11_BIND_SHADER_RESOURCE)?;
        let mut reads = [None, None];
        for (r, f) in reads.iter_mut().zip([one, two]) {
            let d = D3D11_SHADER_RESOURCE_VIEW_DESC {
                Format: f, ViewDimension: D3D11_SRV_DIMENSION_TEXTURE2D,
                Anonymous: D3D11_SHADER_RESOURCE_VIEW_DESC_0 { Texture2D: D3D11_TEX2D_SRV { MostDetailedMip: 0, MipLevels: 1 } },
            };
            said(self.device.CreateShaderResourceView(&from, Some(&d), Some(r)), "reading")?;
        }
        let _to = self.texture(p.w as u32, p.h as u32, out, D3D11_BIND_FLAG(D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0))?;
        let mut to = None;
        said(self.device.CreateRenderTargetView(&_to, None, Some(&mut to)), "writing")?;
        let n: [f32; 4] = [c.factor, 0.25 / (w / 2) as f32, 0.0, 0.0];
        let d = D3D11_BUFFER_DESC { ByteWidth: 16, Usage: D3D11_USAGE_DEFAULT, BindFlags: D3D11_BIND_CONSTANT_BUFFER.0 as u32, ..Default::default() };
        let data = D3D11_SUBRESOURCE_DATA { pSysMem: n.as_ptr().cast(), SysMemPitch: 0, SysMemSlicePitch: 0 };
        let mut numbers = None;
        said(self.device.CreateBuffer(&d, Some(&data), Some(&mut numbers)), "numbers")?;
        let name = crate::gpu::texture(gl)?;
        gl.bind_texture(glow::TEXTURE_2D, None);
        let tie = (ways.tie)(self.gl, _to.as_raw(), name.0.get(), glow::TEXTURE_2D, 0);
        if tie.is_null() { gl.delete_texture(name); return Err("the texture can't be shared".into()); }
        Ok(Sheet { w: p.w, h: p.h, deep: p.deep, from, reads, to, numbers, name, tie, _to })
    } }
}

impl Passage {
    /// None: this driver can't
    pub fn new(get: &dyn Fn(&CStr) -> *const c_void) -> Option<Passage> {
        let f = |n: &CStr| { let p = get(n); (p as usize > 3 && p as isize != -1).then_some(p) };
        // (the addresses of functions of exactly these kinds, as the extension says)
        let p = unsafe {
            Some(Passage {
                ways: Ways {
                    open: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle) -> Handle>(f(c"wglDXOpenDeviceNV")?),
                    close: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle) -> i32>(f(c"wglDXCloseDeviceNV")?),
                    tie: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle, Handle, u32, u32, u32) -> Handle>(f(c"wglDXRegisterObjectNV")?),
                    untie: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle, Handle) -> i32>(f(c"wglDXUnregisterObjectNV")?),
                    take: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle, i32, *mut Handle) -> i32>(f(c"wglDXLockObjectsNV")?),
                    give: std::mem::transmute::<*const c_void, unsafe extern "system" fn(Handle, i32, *mut Handle) -> i32>(f(c"wglDXUnlockObjectsNV")?),
                },
                room: None, sheet: None,
            })
        };
        let _ = std::thread::Builder::new().name("programs".into()).spawn(|| { programs(); });
        p
    }

    unsafe fn no_sheet(&mut self, gl: &glow::Context) {
        if let (Some(s), Some(r)) = (self.sheet.take(), &self.room) { unsafe { (self.ways.untie)(r.gl, s.tie); gl.delete_texture(s.name); } }
    }

    /// everything goes (the window's OpenGL is still there)
    pub unsafe fn end(&mut self, gl: &glow::Context) {
        unsafe { self.no_sheet(gl); }
        if let Some(r) = self.room.take() { unsafe { (self.ways.close)(r.gl); } }
    }

    /// The decoder's picture comes in.
    pub unsafe fn bring(&mut self, gl: &glow::Context, p: &Planes, c: &OnCard) -> Result<(), String> { unsafe {
        if self.room.as_ref().is_none_or(|r| r.raw != c.device) {
            self.end(gl);
            self.room = Some(Room::new(&self.ways, c)?);
        }
        if self.sheet.as_ref().is_none_or(|s| (s.w, s.h, s.deep) != (p.w, p.h, p.deep)) {
            self.no_sheet(gl);
            let r = there(self.room.as_ref(), "card")?;
            self.sheet = Some(r.sheet(&self.ways, gl, p, c)?);
        }
        let (r, s) = (there(self.room.as_ref(), "card")?, there(self.sheet.as_ref(), "sheet")?);
        let picture = there(ID3D11Texture2D::from_raw_borrowed(&c.texture), "picture")?;
        let x = &r.context;
        let part = D3D11_BOX { left: 0, top: 0, front: 0, right: (s.w + s.w % 2) as u32, bottom: (s.h + s.h % 2) as u32, back: 1 };
        (c.lock)(c.key);
        x.CopySubresourceRegion(&s.from, 0, 0, 0, 0, picture, c.index, Some(&part));
        x.OMSetRenderTargets(Some(&[s.to.clone()]), None);
        x.RSSetViewports(Some(&[D3D11_VIEWPORT { TopLeftX: 0.0, TopLeftY: 0.0, Width: s.w as f32, Height: s.h as f32, MinDepth: 0.0, MaxDepth: 1.0 }]));
        x.IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
        x.IASetInputLayout(None);
        x.VSSetShader(&r.corners, None);
        x.PSSetShader(&r.both, None);
        x.PSSetShaderResources(0, Some(&s.reads));
        x.PSSetSamplers(0, Some(&[Some(r.soft.clone())]));
        x.PSSetConstantBuffers(0, Some(&[s.numbers.clone()]));
        x.Draw(3, 0);
        x.PSSetShaderResources(0, Some(&[None, None]));
        x.OMSetRenderTargets(None, None);
        (c.unlock)(c.key);
        Ok(())
    } }

    /// What came in last, for as long as `f` draws with it.
    pub unsafe fn with<R>(&self, f: impl FnOnce(glow::NativeTexture) -> R) -> Result<R, String> {
        let (r, s) = (there(self.room.as_ref(), "card")?, there(self.sheet.as_ref(), "sheet")?);
        let mut tie = [s.tie];
        if unsafe { (self.ways.take)(r.gl, 1, tie.as_mut_ptr()) } == 0 { return Err("the card's driver began anew".into()); }
        let out = f(s.name);
        unsafe { (self.ways.give)(r.gl, 1, tie.as_mut_ptr()) };
        Ok(out)
    }
}

/// Whether this computer's OpenGL is a card's (3 or newer), asked of a window nobody sees. Slint would ask for OpenGL ES 2
/// otherwise, with which a card draws the window but not the video; and it doesn't look whether there is any.
pub fn card_draws() -> bool {
    use windows::core::w;
    use windows::Win32::Graphics::Gdi::{GetDC, ReleaseDC};
    use windows::Win32::Graphics::OpenGL::*;
    use windows::Win32::UI::WindowsAndMessaging::{CreateWindowExW, DestroyWindow, WINDOW_EX_STYLE, WS_POPUP};
    const VERSION: u32 = 0x1F02;
    unsafe {
        let Ok(win) = CreateWindowExW(WINDOW_EX_STYLE(0), w!("STATIC"), w!(""), WS_POPUP, 0, 0, 8, 8, None, None, None, None) else { return false };
        let dc = GetDC(Some(win));
        let d = PIXELFORMATDESCRIPTOR {
            nSize: std::mem::size_of::<PIXELFORMATDESCRIPTOR>() as u16, nVersion: 1,
            dwFlags: PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER, iPixelType: PFD_TYPE_RGBA, cColorBits: 32, ..Default::default()
        };
        let mut major = 0;
        let kind = ChoosePixelFormat(dc, &d);
        if kind != 0 && SetPixelFormat(dc, kind, &d).is_ok() {
            if let Ok(c) = wglCreateContext(dc) {
                if wglMakeCurrent(dc, c).is_ok() {
                    let v = glGetString(VERSION);
                    if !v.is_null() { major = CStr::from_ptr(v.cast()).to_string_lossy().split('.').next().and_then(|n| n.trim().parse::<u32>().ok()).unwrap_or(0); }
                    let _ = wglMakeCurrent(dc, HGLRC::default());
                }
                let _ = wglDeleteContext(c);
            }
        }
        ReleaseDC(Some(win), dc);
        let _ = DestroyWindow(win);
        major >= 3
    }
}
