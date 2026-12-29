//! Fixed, disjoint strips for large preview-only CPU passes. The calling
//! thread handles one strip. Workers never see JNI objects or GPU state.
use std::sync::OnceLock;

#[derive(Clone, Copy, Default)]
pub(crate) struct Bands(Option<&'static rayon::ThreadPool>);

impl Bands {
    pub(crate) fn for_pixels(pixels: usize) -> Self {
        static POOL: OnceLock<Option<rayon::ThreadPool>> = OnceLock::new();
        if pixels < 512 * 1024 || cfg!(feature = "resource-audit") {
            return Self::default();
        }
        let pool = POOL.get_or_init(|| {
            if std::thread::available_parallelism().ok()?.get() < 4 { return None; }
            // One shared pair across the editor and zoom, no per-frame threads.
            rayon::ThreadPoolBuilder::new()
                .num_threads(2)
                .stack_size(512 * 1024)
                .thread_name(|i| format!("film-preview-{i}"))
                .build().ok()
        });
        Self(pool.as_ref())
    }

    /// The caller owns all memory until the join, including on unwind.
    pub(crate) fn run<T: Send>(self, [a,b,c]: [T;3], work: impl Fn(T) + Sync) {
        if let Some(pool) = self.0 {
            let f = &work;
            pool.in_place_scope(|scope| {
                scope.spawn(move |_| f(a));
                scope.spawn(move |_| f(b));
                f(c);
            });
        } else {
            work(a);
            work(b);
            work(c);
        }
    }
}
