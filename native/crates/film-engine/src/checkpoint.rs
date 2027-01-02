//! Durable stage-boundary snapshots. Working planes are never aliases of snapshots.
//! A failed/current stage is replayed; a manifest never refers to half-written files.
use serde::{Deserialize, Serialize};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};
const VERSION: &str = "filmroom-streamed-f64-checkpoint-v2";
const BEFORE_DIR_AND_GAMUT_FIX: &str = "filmroom-streamed-f64-checkpoint-v1";
#[cfg(feature = "adreno-gpu")]
const BUFFER: usize = 128 * 1024;
const IO_BUFFER: usize = 1024 * 1024;
fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidData,
        "Invalid or incompatible export checkpoint",
    )
}
fn regular(path: &Path, size: u64) -> io::Result<()> {
    let m = fs::symlink_metadata(path)?;
    if !m.is_file() || m.len() != size {
        return Err(invalid());
    }
    Ok(())
}
fn sync_dir(path: &Path) -> io::Result<()> {
    File::open(path)?.sync_all()
}
fn cancelled(c: &mut (impl FnMut() -> bool + ?Sized)) -> io::Result<()> {
    if c() {
        Err(io::Error::new(
            io::ErrorKind::Interrupted,
            "Export cancelled",
        ))
    } else {
        Ok(())
    }
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Identity {
    version: String,
    width: u32,
    height: u32,
    configuration: String,
    source: String,
    profiles: String,
}
impl Identity {
    /// Reuse the CURRENT export's freshly verified content/data hashes, never
    /// historical path/mtime stamps. Only dependency configuration is replaced.
    pub(crate) fn with_configuration(&self, configuration:String)->io::Result<Self> {
        if configuration.len()>64*1024 {return Err(invalid());}
        let mut identity=self.clone();identity.configuration=configuration;Ok(identity)
    }
    pub(crate) fn dimensions(&self) -> (u32, u32) {
        (self.width, self.height)
    }
    pub fn new(
        data: &Path,
        input: &Path,
        width: u32,
        height: u32,
        configuration: String,
        c: &mut impl FnMut() -> bool,
    ) -> io::Result<Self> {
        Self::new_timed(data, input, width, height, configuration, c).map(|v| v.0)
    }

    pub(crate) fn validate_source(input: &Path, width: u32, height: u32, configuration: &str) -> io::Result<()> {
        if !(1..=40_000).contains(&width)
            || !(1..=40_000).contains(&height)
            || configuration.len() > 64 * 1024
        {
            return Err(invalid());
        }
        regular(input, width as u64 * height as u64 * 12)
    }

    pub(crate) fn new_timed(
        data: &Path,
        input: &Path,
        width: u32,
        height: u32,
        configuration: String,
        c: &mut impl FnMut() -> bool,
    ) -> io::Result<(Self, f64)> {
        Self::validate_source(input, width, height, &configuration)?;
        let start = std::time::Instant::now();
        // Only the live, descriptor-bound queue attempt can supply this
        // hash. Checkpoint planes and the profile tree always hash afresh.
        #[cfg(all(unix, feature = "adreno-gpu"))]
        let source = crate::encoded_source::checkpoint_digest(input, u64::from(width)*u64::from(height)*12, c)
            .unwrap_or_else(|| hash_file(input, c))?;
        #[cfg(not(all(unix, feature = "adreno-gpu")))]
        let source = hash_file(input, c)?;
        let input_ms = start.elapsed().as_secs_f64()*1000.;
        let mut hash = Sha256::new();
        hash_tree(data, data, &mut hash, c)?;
        Ok((Self {
            version: VERSION.into(),
            width,
            height,
            configuration,
            source,
            profiles: hash.finish(),
        }, input_ms))
    }
}
fn collect_tree(
    root: &Path,
    dir: &Path,
    out: &mut Vec<(String, PathBuf)>,
    c: &mut impl FnMut() -> bool,
) -> io::Result<()> {
    let mut entries = fs::read_dir(dir)?.collect::<io::Result<Vec<_>>>()?;
    entries.sort_by_key(|e| e.file_name());
    for e in entries {
        cancelled(c)?;
        let kind = e.file_type()?;
        if kind.is_dir() {
            collect_tree(root, &e.path(), out, c)?;
        } else if kind.is_file() {
            // VersionedEngineAssets rewrites the installer stamp on each APK
            // update. Hash the installed data itself, independent of that stamp.
            if dir == root && e.file_name() == ".prepared-v2" {
                continue;
            }
            let path = e.path();
            let name = path
                .strip_prefix(root)
                .map_err(|_| invalid())?
                .to_string_lossy()
                .into_owned();
            out.push((name, path));
        } else {
            return Err(invalid());
        }
    }
    Ok(())
}
fn hash_tree(
    root: &Path,
    dir: &Path,
    hash: &mut Sha256,
    c: &mut impl FnMut() -> bool,
) -> io::Result<()> {
    let mut files = Vec::new();
    collect_tree(root, dir, &mut files, c)?;
    if files.len() >= 8 && rayon::current_num_threads() > 1 {
        use rayon::prelude::*;
        for batch in files.chunks(32) {
            cancelled(c)?;
            let digests: Vec<io::Result<String>> = batch
                .par_iter()
                .map(|(_, path)| hash_file(path, &mut || false))
                .collect();
            cancelled(c)?;
            for ((name, _), digest) in batch.iter().zip(digests) {
                let digest = digest?;
                hash.update(&(name.len() as u64).to_le_bytes());
                hash.update(name.as_bytes());
                hash.update(digest.as_bytes());
            }
        }
        return Ok(());
    }
    for (name, path) in &files {
        cancelled(c)?;
        hash.update(&(name.len() as u64).to_le_bytes());
        hash.update(name.as_bytes());
        hash.update(hash_file(path, c)?.as_bytes());
    }
    Ok(())
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Plane {
    bytes: u64,
    sha256: String,
}
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    identity: Identity,
    stage: u8,
    metered_ev: Option<f32>,
    planes: Vec<Plane>,
}
/// A private, uncommitted prefix of the finished RGB rows. Its range
/// ends before any tile still owned by a writer. Filesystem support
/// decides whether a second inode is needed. The manifest is unchanged.
#[cfg(feature="adreno-gpu")]
pub(crate) struct RollingOutput {
    #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
    mapped: Option<crate::spool_map::SpoolMap<false>>,
    staging: PathBuf,
    src: PathBuf,
    reader: File,
    copy: Option<File>,
    move_on_commit: bool,
    digest: Sha256,
    buf: Vec<u8>,
    done: u64,
    total: u64,
    pub(crate) worker_ms: f64,
}

#[cfg(feature="adreno-gpu")]
impl Drop for RollingOutput {
    fn drop(&mut self) {
        if !self.staging.as_os_str().is_empty() {
            let _ = fs::remove_file(&self.staging);
        }
    }
}

#[cfg(feature="adreno-gpu")]
impl RollingOutput {
    fn open(root: &Path, src: &Path, total: u64, allow_link: bool, allow_move: bool) -> io::Result<Self> {
        let reader=File::open(src)?;
        let staging=root.join("staging-output.tmp");
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        // The app owns the output until commit. The writer only advances
        // our watermark after the previous band has become immutable.
        let mapped = unsafe { crate::spool_map::SpoolMap::open(&reader, total) };
        #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
        let buf = if mapped.is_none() { vec![0; IO_BUFFER] } else { Vec::new() };
        #[cfg(not(all(unix, target_endian = "little", not(feature = "resource-audit"))))]
        let buf = vec![0; IO_BUFFER];
        let (staging, copy, move_on_commit) = if allow_link && fs::hard_link(src, &staging).is_ok() {
            (staging, None, false)
        } else if allow_move {
            (PathBuf::new(), None, true)
        } else {
            let f = OpenOptions::new().create_new(true).write(true).open(&staging)?;
            (staging, Some(f), false)
        };
        Ok(Self { staging, src:src.to_path_buf(), reader, copy, move_on_commit, digest:Sha256::new(),
            #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
            mapped,
            buf, done:0, total, worker_ms:0. })
    }

    fn advance(&mut self, to:u64, cancel:&mut dyn FnMut()->bool) -> io::Result<()> {
        if to>self.total || to<self.done {return Err(invalid());}
        while self.done<to {
            cancelled(cancel)?;
            let n=(to-self.done).min(IO_BUFFER as u64) as usize;
            #[cfg(all(unix, target_endian = "little", not(feature = "resource-audit")))]
            if let Some(map) = &mut self.mapped {
                // [done, to) is published by the writer and never touched again.
                let chunk = unsafe { map.frozen(self.done, n) };
                self.digest.update(chunk);
                if let Some(dst) = self.copy.as_mut() { dst.write_all(chunk)?; }
                self.done += n as u64;
                map.retire(self.done);
                continue;
            }
            let chunk=&mut self.buf[..n];
            self.reader.read_exact(chunk)?;
            self.digest.update(chunk);
            if let Some(dst)=self.copy.as_mut(){dst.write_all(chunk)?;}
            self.done+=n as u64;
        }
        Ok(())
    }

    pub(crate) fn pending(&self, ready: u64) -> bool { self.done != ready }

    /// Bound the amount of non-interruptible work to at most one small
    /// chunk group per dispatch, irrespective of the full image size.
    pub(crate) fn step(&mut self, ready:u64, quota:u64)->io::Result<()> {
        let t=std::time::Instant::now();
        let end=ready.min(self.done.saturating_add(quota.clamp(BUFFER as u64, 16*1024*1024)));
        self.advance(end,&mut ||false)?;
        self.worker_ms+=t.elapsed().as_secs_f64()*1000.;
        Ok(())
    }

    fn finish_digest(mut self, src: &Path, check: &mut dyn FnMut() -> bool) -> io::Result<String> {
        if self.src != src || !self.move_on_commit { return Err(invalid()); }
        self.advance(self.total, check)?;
        Ok(std::mem::replace(&mut self.digest, Sha256::new()).finish())
    }

    fn finish(mut self, src:&Path, dst:&Path, check:&mut dyn FnMut()->bool)->io::Result<String> {
        if self.src!=src || self.move_on_commit {return Err(invalid());}
        self.advance(self.total, check)?;
        if let Some(f)=self.copy.take(){f.sync_all()?;}
        regular(&self.staging, self.total)?;
        cancelled(check)?;
        fs::rename(&self.staging,dst)?;
        self.staging.clear();
        Ok(std::mem::replace(&mut self.digest, Sha256::new()).finish())
    }
}

pub struct Checkpoints {
    root: PathBuf,
    identity: Identity,
    manifest: Option<Manifest>,
    commit_failed: bool,
    #[cfg(feature="adreno-gpu")]
    pub(crate) rolling: Option<RollingOutput>,
}
impl Checkpoints {
    pub fn open(root: &Path, identity: Identity, c: &mut impl FnMut() -> bool) -> io::Result<Self> {
        Self::open_with_compatible_configurations(root, identity, &[], c)
    }

    pub(crate) fn open_with_compatible_configurations(
        root: &Path,
        identity: Identity,
        compatible: &[String],
        c: &mut impl FnMut() -> bool,
    ) -> io::Result<Self> {
        if root.exists() {
            if !fs::symlink_metadata(root)?.is_dir() {
                return Err(invalid());
            }
        } else {
            fs::create_dir(root)?;
            sync_dir(root.parent().ok_or_else(invalid)?)?;
        }
        let path = root.join("manifest.json");
        let manifest = if path.exists() {
            let m = fs::symlink_metadata(&path)?;
            if !m.is_file() || m.len() > 128 * 1024 {
                return Err(invalid());
            }
            let mut manifest: Manifest =
                serde_json::from_slice(&fs::read(&path)?).map_err(|_| invalid())?;
            let legacy = manifest.identity.version == BEFORE_DIR_AND_GAMUT_FIX;
            let replay = legacy && (manifest.stage >= 4 || manifest.identity.profiles != identity.profiles);
            if legacy {
                manifest.identity.version = VERSION.into();
                // v1 included the APK stamp. A different digest always forces
                // a cold render, including for the early log-exposure stages.
                manifest.identity.profiles.clone_from(&identity.profiles);
            }
            if compatible.contains(&manifest.identity.configuration) {
                manifest.identity.configuration.clone_from(&identity.configuration);
            }
            if manifest.identity != identity
                || !(2..=6).contains(&manifest.stage)
                || manifest.metered_ev.is_some_and(|x| !x.is_finite())
            {
                return Err(invalid());
            }
            let count = if manifest.stage == 6 { 1 } else { 3 };
            let bytes = identity.width as u64
                * identity.height as u64
                * if manifest.stage == 6 { 12 } else { 8 };
            if manifest.planes.len() != count {
                return Err(invalid());
            }
            let dir = root.join(format!("stage-{}", manifest.stage));
            if !fs::symlink_metadata(&dir)?.is_dir() {
                return Err(invalid());
            }
            for (i, p) in manifest.planes.iter().enumerate() {
                let file = dir.join(format!("{i}.bin"));
                if p.bytes != bytes {
                    return Err(invalid());
                }
                regular(&file, bytes)?;
                if hash_file(&file, c)? != p.sha256 {
                    return Err(invalid());
                }
            }
            // Verified v1 log-exposure planes (2/3) are still reusable. The
            // density, grain and final scan (4/5/6) can contain inverted DIR
            // or an sRGB result labelled as wide gamut. Replay these jobs.
            if replay {
                cancelled(c)?;
                fs::remove_file(&path)?;
                sync_dir(root)?;
                None
            } else {
                Some(manifest)
            }
        } else {
            None
        };
        let result = Self {
            root: root.into(),
            identity,
            manifest,
            commit_failed: false,
            #[cfg(feature="adreno-gpu")]
            rolling: None,
        };
        // A killed worker can leave only this unreferenced scratch file.
        #[cfg(feature="adreno-gpu")]
        match fs::remove_file(root.join("staging-output.tmp")) {
            Ok(())=>{},
            Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
            Err(e)=>return Err(e),
        }
        result.remove_obsolete()?;
        Ok(result)
    }
    pub fn stage(&self) -> u8 {
        self.manifest.as_ref().map_or(0, |m| m.stage)
    }
    pub fn metered_ev(&self) -> Option<f32> {
        self.manifest.as_ref().and_then(|m| m.metered_ev)
    }
    fn remove_obsolete(&self) -> io::Result<bool> {
        // Only our fixed namespace; never walk arbitrary paths from the manifest.
        let mut removed = false;
        for stage in 2..=6 {
            if stage != self.stage() {
                let p = self.root.join(format!("stage-{stage}"));
                if p.exists() {
                    fs::remove_dir_all(p)?;
                    removed = true;
                }
            }
        }
        for name in ["pending", "manifest.tmp"] {
            let p = self.root.join(name);
            if p.exists() {
                if p.is_dir() {
                    fs::remove_dir_all(p)?;
                } else {
                    fs::remove_file(p)?;
                }
                removed = true;
            }
        }
        Ok(removed)
    }
    pub fn restore(
        &self,
        destinations: &[PathBuf],
        c: &mut impl FnMut() -> bool,
    ) -> io::Result<()> {
        if self.commit_failed {
            return Err(invalid());
        }
        let manifest = self.manifest.as_ref().ok_or_else(invalid)?;
        if destinations.len() != manifest.planes.len() {
            return Err(invalid());
        }
        for (i, dest) in destinations.iter().enumerate() {
            copy_synced(
                &self.root.join(format!("stage-{}/{i}.bin", manifest.stage)),
                dest,
                c,
            )?;
        }
        Ok(())
    }
    /// The caller exclusively owns the destination and removes it on failure.
    #[cfg(feature = "adreno-gpu")]
    pub(crate) fn restore_output_into(
        &self, output: &mut File, c: &mut impl FnMut() -> bool,
    ) -> io::Result<()> {
        let manifest = self.manifest.as_ref().ok_or_else(invalid)?;
        if self.commit_failed || manifest.stage != 6 || manifest.planes.len() != 1 {
            return Err(invalid());
        }
        let input = File::open(self.root.join("stage-6/0.bin"))?;
        if copy_into_synced(input, output, c)? != manifest.planes[0].sha256 {
            return Err(invalid());
        }
        Ok(())
    }
    /// Verified Stage-6 plane path for read-only consumers that opt into reading
    /// the committed checkpoint directly without duplicating 600+ MiB.
    #[cfg(feature = "adreno-gpu")]
    pub(crate) fn stage6_plane_path(&self) -> Option<PathBuf> {
        let manifest = self.manifest.as_ref()?;
        if self.commit_failed || manifest.stage != 6 || manifest.planes.len() != 1 {
            return None;
        }
        Some(self.root.join("stage-6/0.bin"))
    }
    pub fn commit(
        &mut self,
        stage: u8,
        sources: &[PathBuf],
        metered_ev: Option<f32>,
        c: &mut impl FnMut() -> bool,
    ) -> io::Result<()> {
        self.commit_using(stage, sources, metered_ev, c, |src, dst, cancel| {
            copy_synced(src, dst, cancel)
        })
    }
    #[cfg(feature="adreno-gpu")]
    pub(crate) fn prepare_output(&self, src:&Path, allow_move: bool) -> Option<RollingOutput> {
        let total=u64::from(self.identity.width)*u64::from(self.identity.height)*12;
        RollingOutput::open(&self.root,src,total,true,allow_move).ok()
    }
    /// The only writer has finished. A scoped worker may sync the original
    /// descriptor while we verify the immutable file. Both operations must
    /// succeed before commit_using can publish a manifest. When `allow_move` is
    /// set and hard links are denied (e.g. Android SELinux), atomically rename
    /// the synced source into the checkpoint instead of duplicating 600+ MiB.
    #[cfg(feature = "adreno-gpu")]
    pub(crate) fn commit_frozen_output(
        &mut self, src: &Path, ev: Option<f32>, c: &mut impl FnMut() -> bool,
        writer: Option<&File>, allow_move: bool,
    ) -> io::Result<(&'static str, f64, f64, Option<PathBuf>)> {
        let mut rolling=self.rolling.take();
        let mut mode = "in_result_hash";
        let mut digest_ms = 0.;
        let mut sync_ms = 0.;
        let mut moved = false;
        let expected_total = u64::from(self.identity.width) * u64::from(self.identity.height) * 12;
        self.commit_using(6, &[src.to_owned()], ev, c, |src, dst, mut check| {
            cancelled(check)?;
            let rolling_move = rolling.as_ref().is_some_and(|s| s.move_on_commit);
            if rolling_move && !allow_move {
                return Err(invalid());
            }
            let staged = rolling.is_some();
            let linked = !staged && fs::hard_link(src, dst).is_ok();
            let will_move = rolling_move || (!staged && !linked && allow_move);
            let mut sync = || {
                let at = std::time::Instant::now();
                if let Some(f) = writer {
                    f.sync_all()?;
                    sync_ms = at.elapsed().as_secs_f64()*1000.;
                } else if will_move {
                    #[cfg(unix)]
                    File::open(src)?.sync_all()?;
                    #[cfg(not(unix))]
                    OpenOptions::new().write(true).open(src)?.sync_all()?;
                    sync_ms = at.elapsed().as_secs_f64()*1000.;
                }
                Ok::<(), io::Error>(())
            };
            let mut verify = || -> io::Result<String> {
                let at = std::time::Instant::now();
                let digest = if let Some(stage)=rolling.take() {
                    if stage.move_on_commit {
                        mode = "in_hash_tail";
                        stage.finish_digest(src, check)?
                    } else {
                        mode=if stage.copy.is_some() {"in_copy_tail"} else {"in_hash_tail"};
                        stage.finish(src,dst,check)?
                    }
                } else if linked {
                    hash_file(dst, &mut check)?
                } else if will_move {
                    hash_file(src, &mut check)?
                } else {
                    mode = "in_result_copy";
                    copy_synced(src, dst, check)?
                };
                digest_ms = at.elapsed().as_secs_f64()*1000.;
                Ok(digest)
            };
            let digest = if (writer.is_some() || will_move) && (linked || staged || will_move)
                && rayon::current_thread_index().is_some()
                && rayon::current_num_threads() > 1 {
                let mut completed = Ok(());
                let digest = rayon::in_place_scope(|scope| {
                    scope.spawn(|_| completed = sync());
                    verify()
                });
                completed?;
                digest?
            } else {
                sync()?;
                verify()?
            };
            if will_move {
                regular(src, expected_total)?;
                cancelled(check)?;
                match fs::rename(src, dst) {
                    Ok(()) => {
                        moved = true;
                    }
                    Err(e) if is_cross_device(&e) => {
                        // Cross-filesystem mounts cannot rename; fall back to a
                        // verified copy and leave `src` intact (`moved = false`).
                        mode = "in_result_copy";
                        let copied = copy_synced(src, dst, check)?;
                        if copied != digest {
                            return Err(invalid());
                        }
                    }
                    Err(e) => return Err(e),
                }
            }
            Ok(digest)
        })?;
        let committed_path = if moved { self.stage6_plane_path() } else { None };
        Ok((mode, digest_ms, sync_ms, committed_path))
    }
    fn commit_using(
        &mut self,
        stage: u8,
        sources: &[PathBuf],
        metered_ev: Option<f32>,
        c: &mut impl FnMut() -> bool,
        mut copy: impl FnMut(&Path, &Path, &mut dyn FnMut() -> bool) -> io::Result<String>,
    ) -> io::Result<()> {
        if self.commit_failed
            || !(2..=6).contains(&stage)
            || stage <= self.stage()
            || sources.len() != if stage == 6 { 1 } else { 3 }
        {
            return Err(invalid());
        }
        // On any write/sync/rename failure the object must be reopened. In
        // particular a failed directory fsync may follow a successful manifest
        // swap; retrying against stale in-memory state must not delete it.
        self.commit_failed = true;
        self.remove_obsolete()?;
        let pending = self.root.join("pending");
        fs::create_dir(&pending)?;
        // Remove only the generation created by this call. A failed
        // cross-device copy can otherwise strand a full Stage 6 plane.
        struct Pending<'a>(Option<&'a Path>);
        impl Drop for Pending<'_> {
            fn drop(&mut self) {
                if let Some(dir) = self.0 {
                    let _ = fs::remove_dir_all(dir);
                }
            }
        }
        let mut cleanup = Pending(Some(&pending));
        let expected = self.identity.width as u64
            * self.identity.height as u64
            * if stage == 6 { 12 } else { 8 };
        let mut planes = Vec::new();
        for (i, src) in sources.iter().enumerate() {
            regular(src, expected)?;
            let dst = pending.join(format!("{i}.bin"));
            let sha256 = copy(src, &dst, c)?;
            planes.push(Plane {
                bytes: expected,
                sha256,
            });
        }
        sync_dir(&pending)?;
        cancelled(c)?;
        let manifest = Manifest {
            identity: self.identity.clone(),
            stage,
            metered_ev,
            planes,
        };
        let bytes = serde_json::to_vec(&manifest).map_err(|_| invalid())?;
        #[cfg(test)]
        test_commit_fault("manifest_write", &self.root)?;
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(self.root.join("manifest.tmp"))?;
        f.write_all(&bytes)?;
        #[cfg(test)]
        test_commit_fault("manifest_sync", &self.root)?;
        f.sync_all()?;
        drop(f);
        #[cfg(test)]
        test_commit_fault("generation_rename", &self.root)?;
        fs::rename(&pending, self.root.join(format!("stage-{stage}")))?;
        cleanup.0 = None;
        sync_dir(&self.root)?;
        #[cfg(test)]
        test_commit_fault("generation_renamed", &self.root)?;
        #[cfg(test)]
        test_commit_fault("manifest_rename", &self.root)?;
        fs::rename(
            self.root.join("manifest.tmp"),
            self.root.join("manifest.json"),
        )?;
        #[cfg(test)]
        test_commit_fault("manifest_directory_sync", &self.root)?;
        sync_dir(&self.root)?;
        #[cfg(test)]
        test_commit_fault("manifest_swapped", &self.root)?;
        self.manifest = Some(manifest);
        if self.remove_obsolete()? {
            sync_dir(&self.root)?;
        }
        self.commit_failed = false;
        Ok(())
    }
}
#[cfg(feature="adreno-gpu")]
fn is_cross_device(e: &io::Error) -> bool {
    if e.kind() == io::ErrorKind::CrossesDevices {
        return true;
    }
    #[cfg(unix)]
    {
        return e.raw_os_error() == Some(libc::EXDEV);
    }
    #[cfg(not(unix))]
    false
}
fn copy_synced(
    src: &Path,
    dst: &Path,
    c: &mut (impl FnMut() -> bool + ?Sized),
) -> io::Result<String> {
    let input = File::open(src)?;
    let mut output = OpenOptions::new().write(true).create_new(true).open(dst)?;
    copy_into_synced(input, &mut output, c)
}

fn copy_into_synced(
    mut input: File, output: &mut File, c: &mut (impl FnMut() -> bool + ?Sized),
) -> io::Result<String> {
    let mut hash = Sha256::new();
    let mut buf = vec![0; IO_BUFFER];
    loop {
        cancelled(c)?;
        let n = input.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
        output.write_all(&buf[..n])?;
    }
    output.sync_all()?;
    Ok(hash.finish())
}
pub fn hash_file(path: &Path, c: &mut impl FnMut() -> bool) -> io::Result<String> {
    let mut input = File::open(path)?;
    #[cfg(all(unix, feature = "adreno-gpu", not(feature = "resource-audit")))]
    if let Ok(meta) = input.metadata() {
        let len = meta.len();
        if meta.is_file() && len >= IO_BUFFER as u64 && len <= isize::MAX as u64 {
            use std::os::fd::AsRawFd;
            let map_len = len as usize;
            let ptr = unsafe {
                libc::mmap(
                    std::ptr::null_mut(),
                    map_len,
                    libc::PROT_READ,
                    libc::MAP_PRIVATE,
                    input.as_raw_fd(),
                    0,
                )
            };
            if ptr != libc::MAP_FAILED && !ptr.is_null() {
                struct MapGuard(*mut libc::c_void, usize);
                impl Drop for MapGuard {
                    fn drop(&mut self) {
                        unsafe {
                            let _ = libc::madvise(self.0, self.1, libc::MADV_DONTNEED);
                            let _ = libc::munmap(self.0, self.1);
                        }
                    }
                }
                let _guard = MapGuard(ptr, map_len);
                unsafe {
                    let _ = libc::madvise(ptr, map_len, libc::MADV_SEQUENTIAL);
                }
                let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
                let page = if page > 0 { page as usize } else { 4096 };
                const DONTNEED_WINDOW: usize = 16 * 1024 * 1024;
                let slice = unsafe { std::slice::from_raw_parts(ptr as *const u8, map_len) };
                let mut h = Sha256::new();
                let mut cursor = 0usize;
                let mut released = 0usize;
                for chunk in slice.chunks(IO_BUFFER) {
                    cancelled(c)?;
                    h.update(chunk);
                    cursor += chunk.len();
                    if cursor - released >= DONTNEED_WINDOW {
                        let end = cursor & !(page - 1);
                        if end > released {
                            unsafe {
                                let _ = libc::madvise(
                                    (ptr as *const u8).add(released) as *mut libc::c_void,
                                    end - released,
                                    libc::MADV_DONTNEED,
                                );
                            }
                            released = end;
                        }
                    }
                }
                return Ok(h.finish());
            }
        }
    }
    let mut h = Sha256::new();
    let mut buf = vec![0; IO_BUFFER];
    loop {
        cancelled(c)?;
        let n = input.read(&mut buf)?;
        if n == 0 {
            break;
        }
        h.update(&buf[..n]);
    }
    Ok(h.finish())
}
// Preserve the checkpoint and cache format byte for byte. RustCrypto uses
// SHA-2 instructions on supported ARM64 CPUs and a portable fallback elsewhere.
pub(crate) struct Sha256(sha2::Sha256);
impl Sha256 {
    pub(crate) fn new() -> Self { Self(Default::default()) }
    pub(crate) fn update(&mut self, bytes: &[u8]) {
        sha2::Digest::update(&mut self.0, bytes);
    }
    pub(crate) fn finish(self) -> String {
        format!("{:x}", sha2::Digest::finalize(self.0))
    }
}
// Fault controls exist only in the Rust unit-test binary, never Android builds.
#[cfg(test)]
fn test_commit_fault(phase: &str, root: &Path) -> io::Result<()> {
    let Ok(control) = std::env::var("FILMROOM_COMMIT_FAULT") else {
        return Ok(());
    };
    if control == format!("error:{phase}") {
        return Err(io::Error::from_raw_os_error(28));
    }
    if control == format!("kill:{phase}") {
        fs::write(root.join("test-ready"), b"ready")?;
        loop {
            std::thread::sleep(std::time::Duration::from_secs(1));
        }
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "adreno-gpu")]
    #[test]
    fn rolling_copy_cancels_and_reopens_only_completed_rows() {
        let root = std::env::temp_dir().join(format!("rolling-{}", std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
        }
        let _cleanup = Cleanup(root.clone());
        let identity = Identity {
            version: VERSION.into(), width: 512, height: 128,
            configuration: "copy".into(), source: "rgb".into(), profiles: "profiles".into(),
        };
        let dir = root.join("cp");
        let src = root.join("final.rgb");
        let temp = dir.join("staging-output.tmp");
        let mut writer = File::create(&src).unwrap();
        let total = 512 * 128 * 12;
        let half = total / 2;
        let bytes: Vec<_> = (0..total).map(|i| ((i * 17) % 251) as u8).collect();
        writer.write_all(&bytes[..half]).unwrap();
        let mut cp = Checkpoints::open(&dir, identity.clone(), &mut || false).unwrap();
        let start = || RollingOutput::open(&dir, &src, total as u64, false, false).unwrap();
        let mut prefix = start();
        assert!(!prefix.pending(0));
        prefix.step(half as u64, BUFFER as u64).unwrap();
        assert_eq!(prefix.done, BUFFER as u64);
        assert!(prefix.pending(half as u64));
        prefix.step(half as u64, half as u64).unwrap();
        assert!(!prefix.pending(half as u64));
        assert_eq!(fs::read(&temp).unwrap(), &bytes[..half]);
        assert_eq!(prefix.step(0, half as u64).unwrap_err().kind(), io::ErrorKind::InvalidData);
        assert!(!dir.join("manifest.json").exists());
        cp.rolling = Some(prefix);
        writer.write_all(&bytes[half..]).unwrap();
        let mut calls = 0;
        let err = cp.commit_frozen_output(&src, None, &mut || {
            calls += 1;
            calls == 2
        }, Some(&writer), false).unwrap_err();
        assert_eq!(err.kind(), io::ErrorKind::Interrupted);
        assert!(!temp.exists());
        assert!(!dir.join("manifest.json").exists());
        // Simulate an interrupted process leaving an unreferenced temporary file.
        fs::write(&temp, b"partial").unwrap();
        let mut cp = Checkpoints::open(&dir, identity.clone(), &mut || false).unwrap();
        assert_eq!(cp.stage(), 0);
        assert!(!temp.exists());
        let mut retry = start();
        retry.step(half as u64, half as u64).unwrap();
        cp.rolling = Some(retry);
        let (mode, _, _, moved_path) = cp.commit_frozen_output(&src, Some(0.25),
            &mut || false, Some(&writer), false).unwrap();
        assert_eq!(mode, "in_copy_tail");
        assert!(moved_path.is_none());
        assert!(!temp.exists());
        drop(writer);
        fs::remove_file(src).unwrap();
        let cp = Checkpoints::open(&dir, identity, &mut || false).unwrap();
        assert_eq!(cp.stage(), 6);
        let restored = root.join("restored.rgb");
        cp.restore(std::slice::from_ref(&restored), &mut || false).unwrap();
        assert_eq!(fs::read(restored).unwrap(), bytes);
    }

    #[cfg(feature="adreno-gpu")]
    #[test]
    fn rolling_move_commits_without_copy_and_verifies_stage6() {
        let root = std::env::temp_dir().join(format!("rolling-move-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); }
        }
        let _cleanup = Cleanup(root.clone());
        let identity = Identity {
            version: VERSION.into(), width: 256, height: 128,
            configuration: "move".into(), source: "rgb".into(), profiles: "profiles".into(),
        };
        let dir = root.join("cp");
        let src = root.join("final.rgb");
        let mut writer = File::create(&src).unwrap();
        let total = 256 * 128 * 12;
        let half = total / 2;
        let bytes: Vec<_> = (0..total).map(|i| ((i * 29 + 7) % 251) as u8).collect();
        writer.write_all(&bytes[..half]).unwrap();
        let mut cp = Checkpoints::open(&dir, identity.clone(), &mut || false).unwrap();
        // allow_link=false simulates Android SELinux denying hard_link; allow_move=true enables hash-only + rename.
        let mut rolling = RollingOutput::open(&dir, &src, total as u64, false, true).unwrap();
        assert!(!dir.join("staging-output.tmp").exists());
        rolling.step(half as u64, half as u64).unwrap();
        assert!(!dir.join("staging-output.tmp").exists());
        cp.rolling = Some(rolling);
        writer.write_all(&bytes[half..]).unwrap();
        let (mode, _, _, moved_path) = cp.commit_frozen_output(&src, Some(0.5), &mut || false, Some(&writer), true).unwrap();
        assert_eq!(mode, "in_hash_tail");
        let committed = moved_path.expect("move_on_commit returns stage-6 plane path");
        assert_eq!(committed, dir.join("stage-6/0.bin"));
        assert!(!src.exists());
        assert_eq!(fs::read(&committed).unwrap(), bytes);
        drop(writer);
        let reopened = Checkpoints::open(&dir, identity, &mut || false).unwrap();
        assert_eq!(reopened.stage(), 6);
        assert_eq!(reopened.stage6_plane_path(), Some(committed));
    }

    #[cfg(feature="adreno-gpu")]
    #[test]
    fn immutable_output_parallel_digest_reopens_and_rejects_corruption() {
        let root=std::env::temp_dir().join(format!("final-gpu-hash-{}",std::process::id()));
        fs::create_dir(&root).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup { fn drop(&mut self) { let _=fs::remove_dir_all(&self.0); } }
        let _cleanup=Cleanup(root.clone());
        let identity = Identity { version:VERSION.into(), width:127, height:129,
            configuration:"v4".into(), source:"input".into(), profiles:"profiles".into() };
        let dir=root.join("cp");
        let src=root.join("final.rgb");
        let mut writer=File::create(&src).unwrap();
        let bytes=vec![42u8;127*129*12];
        writer.write_all(&bytes).unwrap();
        let pool=rayon::ThreadPoolBuilder::new().num_threads(4).build().unwrap();
        let initial=Checkpoints::open(&dir,identity.clone(),&mut ||false).unwrap();
        pool.install(||{
            let mut cancelled=initial;
            let mut calls=0;
            let e=cancelled.commit_frozen_output(&src,None,&mut ||{calls+=1;calls==2},Some(&writer),false).unwrap_err();
            assert_eq!(e.kind(),io::ErrorKind::Interrupted);
            assert!(!dir.join("manifest.json").exists());
            let mut retry=Checkpoints::open(&dir,identity.clone(),&mut ||false).unwrap();
            retry.commit_frozen_output(&src,Some(1.),&mut ||false,Some(&writer),false).unwrap();
        });
        drop(writer);
        fs::remove_file(&src).unwrap();
        let restored=Checkpoints::open(&dir,identity.clone(),&mut ||false).unwrap();
        assert_eq!(restored.stage(),6);
        assert_eq!(restored.metered_ev(),Some(1.));
        let file=dir.join("stage-6/0.bin");
        assert_eq!(fs::read(&file).unwrap(),bytes);
        OpenOptions::new().write(true).open(&file).unwrap().write_all(&[0]).unwrap();
        assert!(Checkpoints::open(&dir,identity,&mut ||false).is_err());
    }

    #[test]
    fn sha256_vectors() {
        for (input, expected) in [
            (
                "",
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ),
            (
                "abc",
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ),
            (
                "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq",
                "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            ),
        ] {
            let mut h = Sha256::new();
            for b in input.bytes() {
                h.update(&[b]);
            }
            assert_eq!(h.finish(), expected);
        }
    }
    #[test]
    fn disk_full_during_next_snapshot_preserves_previous_commit() {
        let root = std::env::temp_dir().join(format!("checkpoint-enospc-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        let id = Identity {
            version: VERSION.into(),
            width: 1,
            height: 1,
            configuration: "seed42".into(),
            source: "synthetic".into(),
            profiles: "synthetic".into(),
        };
        let paths: [PathBuf; 3] = std::array::from_fn(|i| {
            let p = root.join(format!("src{i}"));
            fs::write(&p, 0f64.to_le_bytes()).unwrap();
            p
        });
        let dir = root.join("checkpoint");
        let mut c = Checkpoints::open(&dir, id.clone(), &mut || false).unwrap();
        c.commit(2, &paths, None, &mut || false).unwrap();
        let before = fs::read(dir.join("manifest.json")).unwrap();
        let mut calls = 0;
        let result = c.commit_using(3, &paths, None, &mut || false, |src, dst, cancel| {
            calls += 1;
            if calls == 2 {
                Err(io::Error::from_raw_os_error(28))
            } else {
                copy_synced(src, dst, cancel)
            }
        });
        assert_eq!(result.unwrap_err().raw_os_error(), Some(28));
        assert!(!dir.join("pending").exists(), "failed copy left a partial generation");
        assert_eq!(before, fs::read(dir.join("manifest.json")).unwrap());
        assert_eq!(
            Checkpoints::open(&dir, id, &mut || false).unwrap().stage(),
            2
        );
        assert!(!dir.join("pending").exists());
        fs::remove_dir_all(root).unwrap();
    }
    fn fault_identity() -> Identity {
        Identity {
            version: VERSION.into(),
            width: 1,
            height: 1,
            configuration: "seed42".into(),
            source: "synthetic".into(),
            profiles: "synthetic".into(),
        }
    }
    #[test]
    fn apk_stamp_change_replays_v1_and_keeps_verified_v2_data() {
        let root = std::env::temp_dir().join(format!("checkpoint-apk-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let assets = root.join("assets");
        fs::create_dir_all(&assets).unwrap();
        let input = root.join("input");
        fs::write(&input, [0u8; 12]).unwrap();
        fs::write(assets.join("profile"), b"film").unwrap();
        let stamp = assets.join(".prepared-v2");
        fs::write(&stamp, b"assets-v2:1").unwrap();
        let identity = || Identity::new(&assets, &input, 1, 1, "test".into(), &mut || false).unwrap();
        let mut old = identity();
        old.version = BEFORE_DIR_AND_GAMUT_FIX.into();
        old.profiles = "old digest including APK stamp".into();
        let dir = root.join("checkpoint");
        let mut cp = Checkpoints::open(&dir, old, &mut || false).unwrap();
        let plane = root.join("plane");
        fs::write(&plane, [0u8; 8]).unwrap();
        cp.commit(3, &vec![plane; 3], None, &mut || false).unwrap();
        fs::write(&stamp, b"assets-v2:2").unwrap();
        let mut cp = Checkpoints::open(&dir, identity(), &mut || false).unwrap();
        assert_eq!(cp.stage(), 0);
        cp.commit(6, &[input.clone()], None, &mut || false).unwrap();
        fs::write(&stamp, b"assets-v2:3").unwrap();
        let cp = Checkpoints::open(&dir, identity(), &mut || false).unwrap();
        assert_eq!(cp.stage(), 6);
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn upgrade_replays_legacy_density_and_scans_only_after_validation() {
        let root = std::env::temp_dir().join(format!("checkpoint-upgrade-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir(&root).unwrap();
        for stage in 2..=6 {
            let dir = root.join(format!("job-{stage}"));
            let mut old = fault_identity();
            old.version = BEFORE_DIR_AND_GAMUT_FIX.into();
            let mut cp = Checkpoints::open(&dir, old, &mut || false).unwrap();
            let src = root.join("input");
            fs::write(&src, vec![0u8; if stage == 6 { 12 } else { 8 }]).unwrap();
            let planes = vec![src; if stage == 6 { 1 } else { 3 }];
            cp.commit(stage, &planes, None, &mut || false).unwrap();
            let mut different = fault_identity();
            different.source = "different".into();
            assert!(Checkpoints::open(&dir, different, &mut || false).is_err());
            assert!(dir.join("manifest.json").is_file());
            let mut cp = Checkpoints::open(&dir, fault_identity(), &mut || false).unwrap();
            if stage < 4 {
                assert_eq!(cp.stage(), stage);
            } else {
                assert_eq!(cp.stage(), 0);
                assert!(!dir.join("manifest.json").exists());
                cp.commit(stage, &planes, None, &mut || false).unwrap();
                let resumed = Checkpoints::open(&dir, fault_identity(), &mut || false).unwrap();
                assert_eq!(resumed.stage(), stage);
            }
        }
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn commit_fault_worker() {
        let Ok(root) = std::env::var("FILMROOM_COMMIT_ROOT") else {
            return;
        };
        let root = Path::new(&root);
        let sources: [PathBuf; 3] = std::array::from_fn(|i| root.join(format!("src{i}")));
        let mut c =
            Checkpoints::open(&root.join("checkpoint"), fault_identity(), &mut || false).unwrap();
        let error = c.commit(3, &sources, None, &mut || false).unwrap_err();
        assert_eq!(error.raw_os_error(), Some(28));
        // Failed commit state must not be reused after a possibly successful
        // manifest swap followed by an fsync error. Reopen is authoritative.
        assert!(c.commit(3, &sources, None, &mut || false).is_err());
    }
    #[test]
    fn crash_and_enospc_at_manifest_transition_boundaries() {
        use std::{
            process::{Command, Stdio},
            time::{Duration, Instant},
        };
        for (control, expected) in [
            ("kill:generation_renamed", 2),
            ("kill:manifest_swapped", 3),
            ("error:manifest_write", 2),
            ("error:manifest_sync", 2),
            ("error:generation_rename", 2),
            ("error:manifest_rename", 2),
            ("error:manifest_directory_sync", 3),
        ] {
            let root = std::env::temp_dir().join(format!(
                "checkpoint-switch-{}-{}",
                std::process::id(),
                control.replace(':', "-")
            ));
            let _ = fs::remove_dir_all(&root);
            fs::create_dir(&root).unwrap();
            let sources: [PathBuf; 3] = std::array::from_fn(|i| {
                let p = root.join(format!("src{i}"));
                fs::write(&p, 0f64.to_le_bytes()).unwrap();
                p
            });
            let dir = root.join("checkpoint");
            let mut c = Checkpoints::open(&dir, fault_identity(), &mut || false).unwrap();
            c.commit(2, &sources, None, &mut || false).unwrap();
            for p in &sources {
                fs::write(p, 1f64.to_le_bytes()).unwrap();
            }
            let mut child = Command::new(std::env::current_exe().unwrap())
                .args([
                    "--exact",
                    "checkpoint::tests::commit_fault_worker",
                    "--nocapture",
                ])
                .env("FILMROOM_COMMIT_ROOT", &root)
                .env("FILMROOM_COMMIT_FAULT", control)
                .stdout(Stdio::null())
                .stderr(Stdio::inherit())
                .spawn()
                .unwrap();
            if control.starts_with("kill:") {
                let start = Instant::now();
                while !dir.join("test-ready").exists() {
                    if let Some(status) = child.try_wait().unwrap() {
                        panic!("worker exited before kill point: {status}");
                    }
                    if start.elapsed() > Duration::from_secs(30) {
                        let _ = child.kill();
                        panic!("fault worker timeout");
                    }
                    std::thread::sleep(Duration::from_millis(10));
                }
                child.kill().unwrap();
                assert!(!child.wait().unwrap().success());
            } else {
                assert!(child.wait().unwrap().success());
            }
            let c = Checkpoints::open(&dir, fault_identity(), &mut || false).unwrap();
            assert_eq!(c.stage(), expected, "{control}");
            let restored: [PathBuf; 3] = std::array::from_fn(|i| root.join(format!("restored{i}")));
            c.restore(&restored, &mut || false).unwrap();
            for p in restored {
                assert_eq!(
                    fs::read(p).unwrap(),
                    if expected == 2 { 0f64 } else { 1f64 }.to_le_bytes()
                );
            }
            fs::remove_dir_all(root).unwrap();
        }
    }
}
