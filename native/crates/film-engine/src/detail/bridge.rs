//! Preview-only handle, operation and private-directory ownership. Never uses export jobs.
//! Private roots must not be modified concurrently by the caller while operations run.
use super::{
    CancellationToken, DetailConfig, DetailContext, DetailError, DetailIdentity, OwnedDetailTile,
    ResourcePlan,
};
use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Component, Path, PathBuf},
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, AtomicU8, AtomicU64, Ordering},
    },
    time::{SystemTime, UNIX_EPOCH},
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BridgeError {
    InvalidHandle,
    InvalidOperation,
    InvalidScope,
    Busy,
    Cancelled,
    GpuCompletionUncertain,
    GpuExecutionFailed,
    Unsupported,
    Budget,
    StorageBudget,
    MemoryPlan,
    InvalidRequest,
    Processing,
}
impl BridgeError {
    pub fn code(self) -> &'static str {
        match self {
            Self::InvalidHandle => "INVALID_HANDLE",
            Self::InvalidOperation => "INVALID_OPERATION",
            Self::InvalidScope => "INVALID_SCOPE",
            Self::Busy => "BUSY",
            Self::Cancelled => "CANCELLED",
            Self::GpuCompletionUncertain => "GPU_COMPLETION_UNCERTAIN",
            Self::GpuExecutionFailed => "GPU_EXECUTION_FAILED",
            Self::Unsupported => "UNSUPPORTED",
            Self::Budget => "BUDGET_EXCEEDED",
            Self::StorageBudget => "STORAGE_BUDGET",
            Self::MemoryPlan => "WORKING_MEMORY_BUDGET",
            Self::InvalidRequest => "INVALID_REQUEST",
            Self::Processing => "PROCESSING_FAILED",
        }
    }
    pub fn message(self) -> &'static str {
        match self {
            Self::InvalidHandle => "Detail session is unavailable",
            Self::InvalidOperation => "Detail operation is unavailable or already used",
            Self::InvalidScope => "Detail paths must remain in the private preview scope",
            Self::Busy => "A detail operation is already running",
            Self::Cancelled => "Detail operation was cancelled",
            Self::GpuCompletionUncertain => "GPU completion is uncertain; restart before rendering",
            Self::GpuExecutionFailed => "GPU detail failed; context cannot publish CPU replacement pixels",
            Self::Unsupported => "Requested detail mode requires an unsupported global stage",
            Self::Budget => "Detail resource budget is insufficient",
            Self::StorageBudget => "Detail temporary storage budget is insufficient",
            Self::MemoryPlan => "Detail working-memory plan exceeds budget",
            Self::InvalidRequest => "Detail request is invalid",
            Self::Processing => "Detail processing failed",
        }
    }
}
impl std::fmt::Display for BridgeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message())
    }
}
impl std::error::Error for BridgeError {}
impl From<DetailError> for BridgeError {
    fn from(e: DetailError) -> Self {
        match e {
            DetailError::Cancelled => Self::Cancelled,
            DetailError::GpuCompletionUncertain => Self::GpuCompletionUncertain,
            DetailError::GpuExecutionFailed => Self::GpuExecutionFailed,
            DetailError::InvalidGeometry(_) => Self::InvalidRequest,
            DetailError::BudgetExceeded { .. } => Self::Budget,
            DetailError::StorageBudgetExceeded { .. } => Self::StorageBudget,
            DetailError::MemoryPlanExceeded { .. } => Self::MemoryPlan,
            DetailError::Unsupported(_) => Self::Unsupported,
            DetailError::Processing(_) => Self::Processing,
        }
    }
}
pub type Result<T> = std::result::Result<T, BridgeError>;
const MARKER: &[u8] = b"filmroom-owned-detail-session-v1\n";
const MAX_PENDING: usize = 64;
// Positive tagged IDs distinguish detail handles from the legacy engine's
// small monotonic handle namespace. Never wrap or carry out of this tag.
const ID_START: u64 = 0x4445_0000_0000_0000;
const ID_END: u64 = 0x4446_0000_0000_0000;
static NEXT: AtomicU64 = AtomicU64::new(ID_START);
fn next_id() -> Result<u64> {
    NEXT.fetch_update(Ordering::AcqRel, Ordering::Acquire, |n| {
        if n < ID_END { Some(n + 1) } else { None }
    })
    .map_err(|_| BridgeError::Processing)
}
fn registry() -> &'static Mutex<HashMap<u64, Arc<Session>>> {
    static R: OnceLock<Mutex<HashMap<u64, Arc<Session>>>> = OnceLock::new();
    R.get_or_init(|| Mutex::new(HashMap::new()))
}
struct Operation {
    token: CancellationToken,
    state: AtomicU8,
}
struct Session {
    closed: AtomicBool,
    active: AtomicBool,
    data: PathBuf,
    sources: PathBuf,
    context: Mutex<Option<Arc<DetailContext>>>,
    // One RGBA operation at a time. This is the existing planned JNI RGB
    // output plane, owned and retired by the same session as the context.
    rgb: Mutex<Vec<f32>>,
    #[cfg(feature="adreno-gpu")]
    reuse: Mutex<Option<Arc<super::gpu::ReuseSlot>>>,
    operations: Mutex<HashMap<u64, Arc<Operation>>>,
    _directory: SessionDirectory,
}
struct SessionDirectory {
    path: PathBuf,
    _lease: File,
}
impl Drop for SessionDirectory {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.path);
    }
}

/// A result keeps the operation, context and private directory alive through JNI copy.
pub struct OperationLease {
    session: Arc<Session>,
    operation: Arc<Operation>,
    id: u64,
}
impl OperationLease {
    pub fn check_publish(&self) -> Result<()> {
        if self.session.closed.load(Ordering::Acquire) || self.operation.token.cancelled() {
            Err(BridgeError::Cancelled)
        } else {
            Ok(())
        }
    }
}
impl Drop for OperationLease {
    fn drop(&mut self) {
        self.operation.state.store(2, Ordering::Release);
        if let Ok(mut ops) = self.session.operations.lock() {
            ops.remove(&self.id);
        }
        self.session.active.store(false, Ordering::Release);
    }
}
pub struct BuildResult {
    context: Arc<DetailContext>,
    pub identity: DetailIdentity,
    pub plan: ResourcePlan,
    pub lease: OperationLease,
}
impl BuildResult {
    pub fn context(&self) -> &DetailContext {
        &self.context
    }
    pub fn check_publish(&self) -> Result<()> {
        self.lease.check_publish()
    }
}
pub struct TileResult {
    pub tile: OwnedDetailTile,
    pub lease: OperationLease,
}
impl TileResult {
    pub fn check_publish(&self) -> Result<()> {
        self.lease.check_publish()
    }
}

fn strict_path(path: &Path, directory: bool) -> Result<PathBuf> {
    if !path.is_absolute()
        || path
            .components()
            .any(|c| matches!(c, Component::ParentDir | Component::CurDir))
    {
        return Err(BridgeError::InvalidScope);
    }
    let canonical = fs::canonicalize(path).map_err(|_| BridgeError::InvalidScope)?;
    if canonical.as_os_str() != path.as_os_str() {
        return Err(BridgeError::InvalidScope);
    }
    let mut current = PathBuf::new();
    for part in path.components() {
        current.push(part);
        let m = fs::symlink_metadata(&current).map_err(|_| BridgeError::InvalidScope)?;
        if m.file_type().is_symlink() {
            return Err(BridgeError::InvalidScope);
        }
    }
    let m = fs::symlink_metadata(path).map_err(|_| BridgeError::InvalidScope)?;
    if (directory && !m.is_dir()) || (!directory && !m.is_file()) {
        return Err(BridgeError::InvalidScope);
    }
    Ok(canonical)
}
fn validate_tree(root: &Path) -> Result<()> {
    let mut todo = vec![root.to_path_buf()];
    let mut count = 0usize;
    while let Some(dir) = todo.pop() {
        for entry in fs::read_dir(dir).map_err(|_| BridgeError::InvalidScope)? {
            let entry = entry.map_err(|_| BridgeError::InvalidScope)?;
            count += 1;
            if count > 10000 {
                return Err(BridgeError::InvalidScope);
            }
            let kind = entry.file_type().map_err(|_| BridgeError::InvalidScope)?;
            if kind.is_symlink() {
                return Err(BridgeError::InvalidScope);
            }
            if kind.is_dir() {
                todo.push(entry.path())
            } else if !kind.is_file() {
                return Err(BridgeError::InvalidScope);
            }
        }
    }
    Ok(())
}
#[cfg(unix)]
fn private_dir(path: &Path) -> Result<()> {
    use std::os::unix::fs::DirBuilderExt;
    let mut b = fs::DirBuilder::new();
    b.mode(0o700)
        .create(path)
        .map_err(|_| BridgeError::InvalidScope)
}
#[cfg(not(unix))]
fn private_dir(_: &Path) -> Result<()> {
    Err(BridgeError::Unsupported)
}
#[cfg(any(target_os = "linux", target_os = "android"))]
fn lease(path: &Path, create: bool) -> Result<File> {
    use std::os::{fd::AsRawFd, unix::fs::OpenOptionsExt};
    unsafe extern "C" {
        fn flock(fd: std::os::raw::c_int, operation: std::os::raw::c_int) -> std::os::raw::c_int;
    }
    let mut options = OpenOptions::new();
    options
        .read(true)
        .write(true)
        .custom_flags(0x20000)
        .mode(0o600);
    if create {
        options.create_new(true);
    }
    let file = options.open(path).map_err(|_| BridgeError::InvalidScope)?;
    if unsafe { flock(file.as_raw_fd(), 2 | 4) } != 0 {
        return Err(BridgeError::Busy);
    }
    Ok(file)
}
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn lease(_: &Path, _: bool) -> Result<File> {
    Err(BridgeError::Unsupported)
}
fn scopes(root: &Path) -> Result<(PathBuf, PathBuf, PathBuf)> {
    let root = strict_path(root, true)?;
    let data = strict_path(&root.join("files/engine-data"), true)?;
    let preview = strict_path(&root.join("cache/detail-preview"), true)?;
    let sources = strict_path(&preview.join("sources"), true)?;
    Ok((data, preview, sources))
}

/// Only exact-marker directories with an obtainable OS lease are removed.
/// Another live process's lease prevents cleanup even after PID reuse.
pub fn cleanup_orphans(root: &Path) -> Result<usize> {
    let (_, preview, _) = scopes(root)?;
    let parent = preview.join("sessions");
    if !parent.exists() {
        return Ok(0);
    }
    let parent = strict_path(&parent, true)?;
    let mut count = 0;
    for item in fs::read_dir(parent).map_err(|_| BridgeError::InvalidScope)? {
        let item = item.map_err(|_| BridgeError::InvalidScope)?;
        let name = item.file_name();
        if !name.to_string_lossy().starts_with("owned-") {
            continue;
        }
        if !item
            .file_type()
            .map_err(|_| BridgeError::InvalidScope)?
            .is_dir()
        {
            continue;
        }
        let path = item.path();
        if strict_path(&path, true).is_err() {
            continue;
        }
        let marker = path.join("owner.marker");
        if strict_path(&marker, false).is_err() {
            continue;
        }
        let metadata = fs::metadata(&marker).map_err(|_| BridgeError::InvalidScope)?;
        if metadata.len() != MARKER.len() as u64 {
            continue;
        }
        let mut bytes = Vec::new();
        File::open(&marker)
            .and_then(|mut f| f.read_to_end(&mut bytes))
            .map_err(|_| BridgeError::InvalidScope)?;
        if bytes != MARKER {
            continue;
        }
        let Ok(_lease) = lease(&path.join("owner.lock"), false) else {
            continue;
        };
        fs::remove_dir_all(&path).map_err(|_| BridgeError::InvalidScope)?;
        count += 1;
    }
    Ok(count)
}
pub fn create(root: &Path) -> Result<u64> {
    let (data, preview, sources) = scopes(root)?;
    validate_tree(&data)?;
    let parent = preview.join("sessions");
    if !parent.exists() {
        match private_dir(&parent) {
            Ok(()) => (),
            Err(e) => {
                if !parent.exists() {
                    return Err(e);
                }
            }
        }
    }
    strict_path(&parent, true)?;
    let id = next_id()?;
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| BridgeError::Processing)?
        .as_nanos();
    let path = parent.join(format!("owned-{}-{now}-{id}", std::process::id()));
    private_dir(&path)?;
    // Install lease before the recognizable marker so an incomplete creator is
    // never mistaken for an abandoned context.
    let lock = match lease(&path.join("owner.lock"), true) {
        Ok(v) => v,
        Err(e) => {
            let _ = fs::remove_dir_all(&path);
            return Err(e);
        }
    };
    let directory = SessionDirectory { path, _lease: lock };
    let mut marker = OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(directory.path.join("owner.marker"))
        .map_err(|_| BridgeError::InvalidScope)?;
    marker
        .write_all(MARKER)
        .map_err(|_| BridgeError::InvalidScope)?;
    drop(marker);
    let session = Arc::new(Session {
        closed: AtomicBool::new(false),
        active: AtomicBool::new(false),
        data,
        sources,
        context: Mutex::new(None),
        rgb: Mutex::new(Vec::new()),
        #[cfg(feature="adreno-gpu")]
        reuse: Mutex::new(None),
        operations: Mutex::new(HashMap::new()),
        _directory: directory,
    });
    registry()
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .insert(id, session);
    Ok(id)
}
/// Kotlin prepays one passive slot per photo, separate from session peaks.
/// Retirement does not wait for GPU work: in-flight arrays are already paid
/// by the active session and a retired owner rejects any late transfer.
#[cfg(feature="adreno-gpu")]
pub(super) fn set_original_reuse(session:u64, owner:u64, bytes:usize) -> Result<()> {
    use super::gpu::ReuseSlot;
    static SLOTS: OnceLock<Mutex<HashMap<u64, Arc<ReuseSlot>>>> = OnceLock::new();
    let mut slots=SLOTS.get_or_init(Default::default).lock().map_err(|_|BridgeError::Processing)?;
    if owner==0 {return Err(BridgeError::InvalidRequest);}
    if session==0 && bytes==0 {
        if let Some(old)=slots.get(&owner) {old.retire().map_err(BridgeError::from)?;}
        slots.remove(&owner);
        return Ok(());
    }
    let session=get(session)?;
    let mut target=session.reuse.lock().map_err(|_|BridgeError::Processing)?;
    if target.is_some() || session.active.load(Ordering::Acquire)
        || session.context.lock().map_err(|_|BridgeError::Processing)?.is_some() {
        return Err(BridgeError::InvalidRequest);
    }
    if let Some(slot)=slots.get(&owner) {
        if !slot.matches(&session.data,bytes) {return Err(BridgeError::InvalidRequest);}
        *target=Some(slot.clone());
    } else {
        if slots.len()>=8 {return Err(BridgeError::Budget);}
        let slot=Arc::new(ReuseSlot::new(&session.data,bytes).ok_or(BridgeError::InvalidRequest)?);
        slots.insert(owner,slot.clone());
        *target=Some(slot);
    }
    Ok(())
}
fn get(id: u64) -> Result<Arc<Session>> {
    if id == 0 {
        return Err(BridgeError::InvalidHandle);
    }
    let s = registry()
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .get(&id)
        .cloned()
        .ok_or(BridgeError::InvalidHandle)?;
    if s.closed.load(Ordering::Acquire) {
        Err(BridgeError::InvalidHandle)
    } else {
        Ok(s)
    }
}
pub fn begin_operation(session: u64) -> Result<u64> {
    let s = get(session)?;
    let mut ops = s.operations.lock().map_err(|_| BridgeError::Processing)?;
    if s.closed.load(Ordering::Acquire) {
        return Err(BridgeError::InvalidHandle);
    }
    if ops.len() >= MAX_PENDING {
        return Err(BridgeError::Busy);
    }
    let id = next_id()?;
    ops.insert(
        id,
        Arc::new(Operation {
            token: CancellationToken::new(),
            state: AtomicU8::new(0),
        }),
    );
    Ok(id)
}
/// Best effort only. A contended table, a retired build or an old operation
/// may miss the optimization, but must never stall cancellation or a new owner.
pub fn update_original_focus(session: u64, operation: u64, center: Option<(u32, u32)>) -> bool {
    let Ok(sessions) = registry().try_lock() else { return false };
    let Some(owner) = sessions.get(&session) else { return false };
    let Ok(operations) = owner.operations.try_lock() else { return false };
    let Some(op) = operations.get(&operation) else { return false };
    if owner.closed.load(Ordering::Acquire) || op.state.load(Ordering::Acquire) == 2 || op.token.cancelled() {
        return false;
    }
    op.token.update_proof_center(center);
    true
}
pub fn cancel(session: u64, operation: u64) -> Result<()> {
    let s = get(session)?;
    let ops = s.operations.lock().map_err(|_| BridgeError::Processing)?;
    let op = ops.get(&operation).ok_or(BridgeError::InvalidOperation)?;
    op.token.cancel();
    Ok(())
}
/// Abandon a never-executed operation; running operations retain their own lease.
pub fn release_operation(session: u64, operation: u64) -> Result<()> {
    let s = get(session)?;
    let mut ops = s.operations.lock().map_err(|_| BridgeError::Processing)?;
    let op = ops
        .remove(&operation)
        .ok_or(BridgeError::InvalidOperation)?;
    op.token.cancel();
    Ok(())
}
pub fn destroy(session: u64) -> Result<()> {
    let s = registry()
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .remove(&session)
        .ok_or(BridgeError::InvalidHandle)?;
    s.closed.store(true, Ordering::Release);
    let ops = s.operations.lock().map_err(|_| BridgeError::Processing)?;
    for op in ops.values() {
        op.token.cancel()
    }
    Ok(())
}
fn acquire(session: u64, operation: u64) -> Result<OperationLease> {
    let s = get(session)?;
    let op = s
        .operations
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .get(&operation)
        .cloned()
        .ok_or(BridgeError::InvalidOperation)?;
    if op
        .state
        .compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err(BridgeError::InvalidOperation);
    }
    if s.active
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        op.state.store(2, Ordering::Release);
        s.operations
            .lock()
            .map_err(|_| BridgeError::Processing)?
            .remove(&operation);
        return Err(BridgeError::Busy);
    }
    let lease = OperationLease {
        session: s,
        operation: op,
        id: operation,
    };
    lease.check_publish()?;
    Ok(lease)
}
pub fn plan(config: &DetailConfig) -> Result<ResourcePlan> {
    DetailContext::preflight(config).map_err(Into::into)
}
fn scoped_source(sources: &Path, source: &Path, original_grid: bool) -> Result<PathBuf> {
    if source.is_absolute()
        || source
            .components()
            .any(|c| !matches!(c, Component::Normal(_)))
    {
        return Err(BridgeError::InvalidScope);
    }
    let normalized: PathBuf = source.components().collect();
    if normalized.as_os_str() != source.as_os_str() {
        return Err(BridgeError::InvalidScope);
    }
    let source = if let Ok(relative) = source.strip_prefix("sources") {
        if relative.as_os_str().is_empty() { return Err(BridgeError::InvalidScope); }
        strict_path(&sources.join(relative), false)?
    } else if original_grid {
        // Borrow only the private, immutable RAW/HEIC linear spool. A relative path
        // elsewhere in cache (or a sibling of the expected leaf) is never accepted.
        let name = source.strip_prefix("photo-sources").ok().and_then(Path::to_str)
            .and_then(|s| s.strip_suffix(".rgb"))
            .and_then(|s| s.strip_prefix("raw-source-").or_else(|| s.strip_prefix("heic-source-")))
            .ok_or(BridgeError::InvalidScope)?;
        if name.len() != 36 || !name.bytes().enumerate().all(|(i,b)| match i {
            8 | 13 | 18 | 23 => b == b'-',
            _ => b.is_ascii_hexdigit(),
        }) { return Err(BridgeError::InvalidScope); }
        let cache = sources.parent().and_then(Path::parent).ok_or(BridgeError::InvalidScope)?;
        strict_path(&cache.join(source), false)?
    } else {
        return Err(BridgeError::InvalidScope);
    };
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if fs::metadata(&source)
            .map_err(|_| BridgeError::InvalidScope)?
            .nlink()
            != 1
        {
            return Err(BridgeError::InvalidScope);
        }
    }
    Ok(source)
}
pub fn build(
    session: u64,
    operation: u64,
    config: DetailConfig,
    source: &Path,
) -> Result<BuildResult> {
    let lease = acquire(session, operation)?;
    plan(&config)?;
    if lease
        .session
        .context
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .is_some()
    {
        return Err(BridgeError::InvalidRequest);
    }
    let source = scoped_source(&lease.session.sources, source, config.original_grid)?;
    #[cfg(feature="adreno-gpu")]
    let slot=lease.session.reuse.lock().map_err(|_|BridgeError::Processing)?.take();
    let context = DetailContext::build_with_slot(
        config,
        &lease.session.data,
        &source,
        &lease.session._directory.path,
        &lease.operation.token,
        #[cfg(feature="adreno-gpu")]
        slot,
    )
    .map_err(BridgeError::from)?;
    lease.check_publish()?;
    let identity = context.identity().clone();
    let plan = context.resource_plan().clone();
    *lease
        .session
        .context
        .lock()
        .map_err(|_| BridgeError::Processing)? = Some(context.clone());
    lease.check_publish()?;
    Ok(BuildResult {
        context,
        identity,
        plan,
        lease,
    })
}
pub fn tile(session: u64, operation: u64, x: usize, y: usize) -> Result<TileResult> {
    let lease = acquire(session, operation)?;
    let context = lease
        .session
        .context
        .lock()
        .map_err(|_| BridgeError::Processing)?
        .clone()
        .ok_or(BridgeError::InvalidRequest)?;
    let tile = context
        .render_cell(x, y, &lease.operation.token)
        .map_err(BridgeError::from)?;
    lease.check_publish()?;
    Ok(TileResult { tile, lease })
}
pub struct RegionResult {
    pub performance:Option<super::DetailPerformance>,
    pub identity:DetailIdentity,
    pub backend:super::DetailBackendInfo,
    pub core_rect:super::Rect,
    pub sample_rect:super::Rect,
    pub lease:OperationLease,
}
impl RegionResult {pub fn check_publish(&self)->Result<()> {self.lease.check_publish()}}
pub fn region_into(session:u64,operation:u64,core:super::Rect,output:&mut[f32])->Result<RegionResult> {
    region_with_lease(acquire(session, operation)?, core, output)
}

pub(super) fn with_region_rgb<T>(
    session: u64, operation: u64, core: super::Rect, samples: usize,
    publish: impl FnOnce(&RegionResult, &[f32]) -> std::result::Result<T, &'static str>,
) -> std::result::Result<T, &'static str> {
    let lease = acquire(session, operation).map_err(|e| e.code())?;
    let owner = lease.session.clone();
    let mut rgb = owner.rgb.lock().map_err(|_| "PROCESSING_FAILED")?;
    if rgb.capacity() < samples {
        // No transient double plane during growth between an edge and centre.
        *rgb = Vec::new();
        rgb.try_reserve_exact(samples).map_err(|_| "WORKING_MEMORY_BUDGET")?;
    }
    rgb.resize(samples, 0.);
    let result = region_with_lease(lease, core, &mut rgb).map_err(|e| e.code())?;
    publish(&result, &rgb)
}

fn region_with_lease(lease: OperationLease, core: super::Rect, output: &mut [f32]) -> Result<RegionResult> {
    let context=lease.session.context.lock().map_err(|_|BridgeError::Processing)?.clone().ok_or(BridgeError::InvalidRequest)?;
    let performance=context.render_region_into_measured(core,output,&lease.operation.token).map_err(BridgeError::from)?;
    lease.check_publish()?;
    let sample=core.expand(1,context.identity().width as usize,context.identity().height as usize);
    Ok(RegionResult{performance,identity:context.identity().clone(),backend:context.backend_info(),core_rect:core,sample_rect:sample,lease})
}
pub fn region_layout(session:u64, core:super::Rect) -> Result<(super::Rect,super::Rect)> {
    let s=get(session)?;
    let context=s.context.lock().map_err(|_|BridgeError::Processing)?;
    let context=context.as_ref().ok_or(BridgeError::InvalidRequest)?;
    if !context.resource_plan().region_output {return Err(BridgeError::Unsupported);}
    let (w,h)=(context.identity().width as usize,context.identity().height as usize);
    if !core.valid(w,h) { return Err(BridgeError::InvalidRequest); }
    Ok((core,context.region_sample(core).map_err(BridgeError::from)?))
}
/// Cheap tile shape query; does not begin/allocate an operation or output plane.
pub fn tile_layout(session: u64, x: usize, y: usize) -> Result<(super::Rect, super::Rect)> {
    let s = get(session)?;
    let context = s.context.lock().map_err(|_| BridgeError::Processing)?;
    let context = context.as_ref().ok_or(BridgeError::InvalidRequest)?;
    let (w, h) = (
        context.identity().width as usize,
        context.identity().height as usize,
    );
    let x = x.checked_mul(256).ok_or(BridgeError::InvalidRequest)?;
    let y = y.checked_mul(256).ok_or(BridgeError::InvalidRequest)?;
    if x >= w || y >= h {
        return Err(BridgeError::InvalidRequest);
    }
    let core = super::Rect {
        x,
        y,
        w: 256.min(w - x),
        h: 256.min(h - y),
    };
    Ok((core, core.expand(1, w, h)))
}

#[cfg(test)]
mod tests {
    use super::*;
    fn root() -> PathBuf {
        let id = next_id().unwrap();
        let p =
            std::env::temp_dir().join(format!("detail-bridge-test-{}-{id}", std::process::id()));
        fs::create_dir(&p).unwrap();
        fs::create_dir_all(p.join("files/engine-data")).unwrap();
        fs::create_dir_all(p.join("cache/detail-preview/sources")).unwrap();
        p
    }
    fn config() -> DetailConfig {
        let mut p = crate::mobile::MobileParams::default();
        p.use_gpu = false;
        DetailConfig {
            original_grid: false,
            original_patch_only: false,
            gpu_attempt: true,
            region_output: true,
            initial_region: None,
            width: 16,
            height: 12,
            params: p,
            source_revision: "s1".into(),
            mapping_revision: "m1".into(),
            data_revision: "d1".into(),
            memory_budget_bytes: 512 * 1024 * 1024,
            disk_budget_bytes: 1024 * 1024 * 1024,
            stage_cache_bytes: 2 * 1024 * 1024,
            spectrum_cache_bytes: 64 * 1024 * 1024,
        }
    }
    #[cfg(feature = "adreno-gpu")]
    #[test]
    fn original_reuse_cannot_cross_data_roots_or_expand_its_prepaid_tier() {
        let one = root();
        let other = root();
        let owner = next_id().unwrap();
        let a = create(&one).unwrap();
        let b = create(&one).unwrap();
        let c = create(&other).unwrap();
        let slot = |id| get(id).unwrap().reuse.lock().unwrap().as_ref().unwrap().clone();
        let attach = |id, mib: usize| set_original_reuse(id, owner, mib * 1024 * 1024);
        assert!(matches!(attach(a, 4), Err(BridgeError::InvalidRequest)));
        attach(a, 8).unwrap();
        let shared = slot(a);
        assert!(matches!(attach(a, 8), Err(BridgeError::InvalidRequest)));
        assert!(matches!(attach(c, 8), Err(BridgeError::InvalidRequest)));
        assert!(matches!(attach(b, 24), Err(BridgeError::InvalidRequest)));
        destroy(a).unwrap();
        assert!(shared.active());
        attach(b, 8).unwrap();
        assert!(Arc::ptr_eq(&shared, &slot(b)));
        // Pressure may retire the photo with an attached session still alive.
        attach(0, 0).unwrap();
        attach(0, 0).unwrap();
        assert!(!slot(b).active());
        destroy(b).unwrap();
        destroy(c).unwrap();
        fs::remove_dir_all(one).unwrap();
        fs::remove_dir_all(other).unwrap();
    }
    #[test]
    fn original_grid_allows_only_leased_linear_spools_and_rejects_links() {
        let root = root();
        let sources = root.join("cache/detail-preview/sources");
        let dir = root.join("cache/photo-sources");
        fs::create_dir(&dir).unwrap();
        for kind in ["raw", "heic"] {
            let relative = PathBuf::from(format!("photo-sources/{kind}-source-01234567-89ab-cdef-abcd-0123456789ab.rgb"));
            let file = root.join("cache").join(&relative);
            fs::write(&file, b"test").unwrap();
            assert!(scoped_source(&sources, &relative, false).is_err());
            assert_eq!(scoped_source(&sources, &relative, true).unwrap(), file);
            #[cfg(unix)]
            {
                fs::hard_link(&file, file.with_extension("linked")).unwrap();
                assert!(scoped_source(&sources, &relative, true).is_err());
            }
        }
        fs::write(dir.join("other.rgb"), b"test").unwrap();
        for bad in ["photo-sources/other.rgb", "photo-sources/../other.rgb", "other.rgb"] {
            assert!(scoped_source(&sources, Path::new(bad), true).is_err());
        }
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn precancel_is_preserved_and_operation_is_single_use() {
        let root = root();
        let session = create(&root).unwrap();
        let op = begin_operation(session).unwrap();
        cancel(session, op).unwrap();
        assert!(matches!(
            build(session, op, config(), Path::new("sources/absent.f32le")),
            Err(BridgeError::Cancelled)
        ));
        assert!(matches!(
            acquire(session, op),
            Err(BridgeError::InvalidOperation)
        ));
        destroy(session).unwrap();
        assert_eq!(
            fs::read_dir(root.join("cache/detail-preview/sessions"))
                .unwrap()
                .count(),
            0
        );
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn destroy_cancels_worker_but_keeps_files_until_worker_exits() {
        let root = root();
        let session = create(&root).unwrap();
        let op = begin_operation(session).unwrap();
        let lease = acquire(session, op).unwrap();
        let dir = lease.session._directory.path.clone();
        let weak = Arc::downgrade(&lease.session);
        let barrier = Arc::new(std::sync::Barrier::new(2));
        let worker_barrier = barrier.clone();
        let worker = std::thread::spawn(move || {
            worker_barrier.wait();
            assert_eq!(lease.check_publish(), Err(BridgeError::Cancelled));
            drop(lease)
        });
        destroy(session).unwrap();
        assert!(dir.exists());
        assert!(weak.upgrade().is_some());
        assert_eq!(cleanup_orphans(&root).unwrap(), 0);
        barrier.wait();
        worker.join().unwrap();
        assert!(!dir.exists());
        assert!(weak.upgrade().is_none());
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn pending_operations_are_bounded_busy_and_abandoned_cleanly() {
        let root = root();
        let session = create(&root).unwrap();
        let ids: Vec<_> = (0..MAX_PENDING)
            .map(|_| begin_operation(session).unwrap())
            .collect();
        assert_eq!(begin_operation(session), Err(BridgeError::Busy));
        let lease = acquire(session, ids[0]).unwrap();
        assert!(matches!(acquire(session, ids[1]), Err(BridgeError::Busy)));
        release_operation(session, ids[0]).unwrap();
        assert_eq!(lease.check_publish(), Err(BridgeError::Cancelled));
        drop(lease);
        assert!(matches!(
            acquire(session, ids[1]),
            Err(BridgeError::InvalidOperation)
        ));
        let lease = acquire(session, ids[2]).unwrap();
        drop(lease);
        for id in ids.iter().skip(3) {
            release_operation(session, *id).unwrap()
        }
        assert!(begin_operation(session).is_ok());
        destroy(session).unwrap();
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn confinement_rejects_absolute_traversal_sibling_and_symlink() {
        let root = root();
        let session = create(&root).unwrap();
        for bad in [
            "/etc/passwd",
            "../input.f32le",
            "sources/../input.f32le",
            "sources/./input.f32le",
            "sources//input.f32le",
            "sources-other/input.f32le",
        ] {
            let op = begin_operation(session).unwrap();
            assert!(
                matches!(
                    build(session, op, config(), Path::new(bad)),
                    Err(BridgeError::InvalidScope)
                ),
                "{bad}"
            );
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::symlink;
            let outside = root.join("outside");
            fs::write(&outside, [0u8; 16]).unwrap();
            symlink(
                &outside,
                root.join("cache/detail-preview/sources/link.f32le"),
            )
            .unwrap();
            let op = begin_operation(session).unwrap();
            assert!(matches!(
                build(session, op, config(), Path::new("sources/link.f32le")),
                Err(BridgeError::InvalidScope)
            ));
            fs::hard_link(
                &outside,
                root.join("cache/detail-preview/sources/hard.f32le"),
            )
            .unwrap();
            let op = begin_operation(session).unwrap();
            assert!(matches!(
                build(session, op, config(), Path::new("sources/hard.f32le")),
                Err(BridgeError::InvalidScope)
            ));
            symlink(&outside, root.join("files/engine-data/profile-link")).unwrap();
            assert!(matches!(create(&root), Err(BridgeError::InvalidScope)));
        }
        destroy(session).unwrap();
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn orphan_cleanup_requires_exact_marker_and_exclusive_lease() {
        let root = root();
        let session = create(&root).unwrap();
        let parent = root.join("cache/detail-preview/sessions");
        let orphan = parent.join("owned-orphan");
        fs::create_dir(&orphan).unwrap();
        fs::write(orphan.join("owner.marker"), MARKER).unwrap();
        let lock = lease(&orphan.join("owner.lock"), true).unwrap();
        let unrelated = parent.join("owned-unrelated");
        fs::create_dir(&unrelated).unwrap();
        fs::write(unrelated.join("owner.marker"), b"not-ours").unwrap();
        assert_eq!(cleanup_orphans(&root).unwrap(), 0);
        drop(lock);
        assert_eq!(cleanup_orphans(&root).unwrap(), 1);
        assert!(!orphan.exists());
        assert!(unrelated.exists());
        assert!(get(session).is_ok());
        destroy(session).unwrap();
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn original_focus_is_retractable_bounded_and_scoped_to_one_operation() {
        let root = root();
        let a = create(&root).unwrap();
        let b = create(&root).unwrap();
        let id = begin_operation(a).unwrap();
        let lease = acquire(a, id).unwrap();
        let token = lease.operation.token.clone();
        let hint = Some((0, 6));
        assert!(!update_original_focus(b, id, hint));
        assert_eq!(token.latest_proof_region(9, 7), None);
        let owner = get(a).unwrap();
        {
            let _held = owner.operations.lock().unwrap();
            assert!(!update_original_focus(a, id, hint));
        }
        // Other parallel tests may briefly hold the process registry.
        let send = |center| {
            for _ in 0..1000 {
                if update_original_focus(a, id, center) { return; }
                std::thread::yield_now();
            }
            panic!("focus did not reach active lease");
        };
        send(hint);
        assert_eq!(token.latest_proof_region(9, 7), Some(super::super::Rect { x: 0, y: 6, w: 1, h: 1 }));
        assert_eq!(token.latest_proof_region(9, 6), None);
        send(None);
        assert_eq!(token.latest_proof_region(9, 7), None);
        send(Some((8, 0)));
        assert_eq!(token.latest_proof_region(9, 7).unwrap().x, 8);
        cancel(a, id).unwrap();
        assert_eq!(token.latest_proof_region(9, 7), None);
        assert!(!update_original_focus(a, id, hint));
        drop(lease);
        let next = acquire(a, begin_operation(a).unwrap()).unwrap();
        assert!(!update_original_focus(a, id, hint));
        assert_eq!(next.operation.token.latest_proof_region(9, 7), None);
        destroy(a).unwrap();
        assert!(!update_original_focus(a, next.id, hint));
        drop(next);
        drop(owner);
        destroy(b).unwrap();
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn wrong_session_cannot_cancel_another_operation() {
        let root = root();
        let a = create(&root).unwrap();
        let b = create(&root).unwrap();
        let op = begin_operation(a).unwrap();
        assert_eq!(cancel(b, op), Err(BridgeError::InvalidOperation));
        let lease = acquire(a, op).unwrap();
        assert_eq!(lease.check_publish(), Ok(()));
        drop(lease);
        destroy(a).unwrap();
        destroy(b).unwrap();
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn tagged_ids_cannot_accidentally_target_legacy_engine_handles() {
        let root = root();
        let data = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../data");
        let old = crate::mobile::create(data.to_str().unwrap()).unwrap();
        let old_owner = crate::mobile::get(old).unwrap();
        let session = create(&root).unwrap();
        let operation = begin_operation(session).unwrap();
        assert!((ID_START..ID_END).contains(&session));
        assert!((ID_START..ID_END).contains(&operation));
        assert_ne!(session, old as u64);
        crate::mobile::cancel(session as i64);
        crate::mobile::destroy(session as i64);
        crate::mobile::cancel(operation as i64);
        crate::mobile::destroy(operation as i64);
        assert!(crate::mobile::get(old).is_ok());
        crate::mobile::check_cancellation(&old_owner, 0).unwrap();
        assert_eq!(destroy(old as u64), Err(BridgeError::InvalidHandle));
        assert_eq!(
            cancel(old as u64, operation),
            Err(BridgeError::InvalidHandle)
        );
        let lease = acquire(session, operation).unwrap();
        assert_eq!(lease.check_publish(), Ok(()));
        drop(lease);
        destroy(session).unwrap();
        crate::mobile::destroy(old);
        fs::remove_dir_all(root).unwrap();
    }
}
