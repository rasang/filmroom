//! Fixed, disjoint strips for large preview-only CPU passes. The calling
//! thread handles one strip. Workers only borrow disjoint slices. The caller owns the JNI and GPU
//! objects through the join, and alone maps, submits or releases them.
use std::sync::OnceLock;

#[derive(Clone, Copy, Default)]
pub struct Bands(Option<&'static rayon::ThreadPool>);

impl Bands {
    pub fn for_pixels(pixels: usize) -> Self {
        static POOL: OnceLock<Option<rayon::ThreadPool>> = OnceLock::new();
        if pixels < 256 * 1024 || cfg!(feature = "resource-audit") {
            return Self::default();
        }
        let pool = POOL.get_or_init(|| {
            let cpus = std::thread::available_parallelism().ok()?.get();
            if cpus < 4 { return None; }
            // Shared across editor, zoom and front-box folds; up to 5 workers + caller = 6 bands.
            let workers = cpus.saturating_sub(1).clamp(2, 5);
            rayon::ThreadPoolBuilder::new()
                .num_threads(workers)
                .stack_size(512 * 1024)
                .thread_name(|i| format!("film-preview-{i}"))
                .build().ok()
        });
        Self(pool.as_ref())
    }

    pub fn stripes(self) -> usize {
        self.0.map_or(1, |pool| pool.current_num_threads() + 1)
    }

    /// The caller owns all memory until the join, including on unwind.
    pub fn run<T: Send>(self, [a,b,c]: [T;3], work: impl Fn(T) + Sync) {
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

    /// Execute up to `stripes()` disjoint work items on the shared pool + caller thread.
    pub fn run_many<T: Send>(self, mut items: Vec<T>, work: impl Fn(T) + Sync) {
        if items.is_empty() {
            return;
        }
        if let Some(pool) = self.0 {
            if items.len() > 1 {
                let last = items.pop().unwrap();
                let f = &work;
                pool.in_place_scope(|scope| {
                    for item in items {
                        scope.spawn(move |_| f(item));
                    }
                    f(last);
                });
                return;
            }
        }
        for item in items {
            work(item);
        }
    }
}
