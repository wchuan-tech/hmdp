/* 巷里 · 前端逻辑（原生 JS，无框架） */
(function () {
  'use strict';

  var API = '/api';
  var TOKEN_KEY = 'xl_token';

  /* ---------------- 基础工具 ---------------- */
  function $(s, r) { return (r || document).querySelector(s); }
  function esc(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }
  /* 优惠券金额的单位是「分」 */
  function fenMoney(fen) {
    if (fen == null) return '-';
    var v = Number(fen) / 100;
    return v % 1 === 0 ? String(v) : v.toFixed(1);
  }
  /* 店铺均价 tb_shop.avg_price 的单位是「元」，不要再除以 100 */
  function yuan(value) {
    if (value == null) return '-';
    return String(Math.round(Number(value)));
  }
  /* 后端金额（余额、券面额、实付）统一用「分」，展示时除以 100 保留两位 */
  function fen2yuan(value) {
    if (value == null) return '-';
    return (Number(value) / 100).toFixed(2);
  }
  function firstImg(images) {
    if (!images) return '';
    return String(images).split(',')[0];
  }
  function toast(msg, ms) {
    var t = $('#toast');
    t.textContent = msg;
    t.hidden = false;
    clearTimeout(t._timer);
    t._timer = setTimeout(function () { t.hidden = true; }, ms || 2200);
  }
  /* 横向分类栏：支持鼠标拖拽 + 滚轮横向滚动（否则桌面端拖不动也看不到末尾） */
  function enableDragScroll(el) {
    if (!el || el._dragBound) return;
    el._dragBound = true;

    var down = false, startX = 0, startLeft = 0, moved = false;

    el.addEventListener('pointerdown', function (e) {
      down = true; moved = false;
      startX = e.clientX; startLeft = el.scrollLeft;
      el.classList.add('dragging');
    });
    el.addEventListener('pointermove', function (e) {
      if (!down) return;
      var dx = e.clientX - startX;
      if (Math.abs(dx) > 4) moved = true;
      el.scrollLeft = startLeft - dx;
    });
    ['pointerup', 'pointerleave', 'pointercancel'].forEach(function (t) {
      el.addEventListener(t, function () { down = false; el.classList.remove('dragging'); });
    });
    // 拖拽结束时抑制一次 click，避免误触分类切换
    el.addEventListener('click', function (e) {
      if (moved) { e.preventDefault(); e.stopPropagation(); moved = false; }
    }, true);

    el.addEventListener('wheel', function (e) {
      if (Math.abs(e.deltaY) > Math.abs(e.deltaX)) {
        el.scrollLeft += e.deltaY;
        e.preventDefault();
      }
    }, { passive: false });
  }

  function loading() { $('#app').innerHTML = '<div class="loading">加载中…</div>'; }
  function empty(text) { $('#app').innerHTML = '<div class="empty">' + esc(text) + '</div>'; }

  /* 图片兜底：仓库里没有真实图片，按分类换成生成的封面图 */
  var TYPE_SLUG = {
    1: 'food', 2: 'ktv', 3: 'hair', 4: 'fitness', 5: 'massage',
    6: 'spa', 7: 'kids', 8: 'bar', 9: 'party', 10: 'nail'
  };
  function coverSlug(typeId) { return TYPE_SLUG[typeId] || 'blog'; }

  window.imgFallback = function (img) {
    if (img.dataset.fb) { img.style.visibility = 'hidden'; return; }
    img.dataset.fb = '1';
    img.src = '/imgs/covers/' + (img.dataset.cover || 'blog') + '.svg';
  };

  // 头像没有对应封面，失败时换成透明像素，露出 CSS 里的渐变底色
  var BLANK = 'data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7';
  window.imgAvatar = function (img) {
    if (img.dataset.fb) { return; }
    img.dataset.fb = '1';
    img.src = BLANK;
  };

  /* ---------------- 请求封装 ---------------- */
  function request(method, path, body, rawBody) {
    var headers = {};
    var token = localStorage.getItem(TOKEN_KEY);
    if (token) headers['authorization'] = token;

    var opts = { method: method, headers: headers };
    if (body !== undefined && body !== null) {
      if (rawBody) { opts.body = body; }
      else { headers['content-type'] = 'application/json'; opts.body = JSON.stringify(body); }
    }

    return fetch(API + path, opts).then(function (res) {
      if (res.status === 401) { openLogin(); throw new Error('请先登录'); }
      return res.json().catch(function () { return {}; });
    }).then(function (json) {
      if (!json || json.success === false) throw new Error((json && json.errorMsg) || '请求失败');
      return json.data;
    });
  }
  var api = {
    get: function (p) { return request('GET', p); },
    post: function (p, b) { return request('POST', p, b); },
    put: function (p, b) { return request('PUT', p, b); },
    postForm: function (p, fd) { return request('POST', p, fd, true); }
  };

  /* ---------------- 用户 / 关注 / 评论辅助 ---------------- */
  var meCache = null;
  var replyTarget = null;

  function clearMe() { meCache = null; }

  function getMe(force) {
    if (!localStorage.getItem(TOKEN_KEY)) return Promise.resolve(null);
    if (meCache && !force) return Promise.resolve(meCache);
    return api.get('/user/me').then(function (u) {
      meCache = u;
      return u;
    }).catch(function () { return null; });
  }

  function fmtTime(s) {
    if (!s) return '';
    return String(s).replace('T', ' ').replace(/\..*$/, '').slice(0, 16);
  }

  function userHref(id) { return '#/user/' + encodeURIComponent(id); }

  function avatarHtml(icon, cls) {
    return '<img class="' + (cls || 'avatar') + '" src="' + esc(icon || '') +
      '" alt="" onerror="imgAvatar(this)">';
  }

  function renderLoginPrompt() {
    $('#app').innerHTML = '<div class="card"><div class="empty">还没有登录</div>' +
      '<button class="btn primary block" id="goLogin">去登录</button></div>';
    $('#goLogin').onclick = openLogin;
  }

  function userRows(list, emptyText) {
    if (!list || !list.length) return '<div class="empty">' + esc(emptyText) + '</div>';
    return list.map(function (u) {
      return '<a class="user-row" href="' + userHref(u.id) + '">' +
        avatarHtml(u.icon) +
        '<div class="user-row-main"><b>' + esc(u.nickName || '巷里用户') + '</b>' +
        '<span class="muted">ID ' + esc(u.id) + '</span></div>' +
        '<span class="muted">查看 ›</span></a>';
    }).join('');
  }

  function setFollowBtn(btn, following) {
    if (!btn) return;
    btn.textContent = following ? '已关注' : '关注';
    btn.dataset.following = following ? '1' : '0';
    btn.classList.toggle('primary', !following);
    btn.classList.toggle('ghost', following);
  }

  function toggleFollow(userId, btn) {
    var following = btn && btn.dataset.following === '1';
    if (btn) btn.disabled = true;
    api.put('/follow/' + userId + '/' + (!following))
      .then(function () {
        setFollowBtn(btn, !following);
        toast(!following ? '已关注' : '已取消关注');
      })
      .catch(function (e) { toast(e.message); })
      .then(function () { if (btn) btn.disabled = false; });
  }

  /* 点赞按钮：先立即改 UI，再用接口结果校正，避免必须刷新页面 */
  function setLikeButton(btn, liked, count) {
    if (!btn) return;
    count = Math.max(0, Number(count) || 0);
    btn.classList.toggle('liked', !!liked);
    btn.dataset.liked = liked ? '1' : '0';
    btn.dataset.count = String(count);
    btn.textContent = '♥ ' + count;
  }

  function bindBlogLikeButtons(root) {
    root.querySelectorAll('[data-like]').forEach(function (btn) {
      if (btn._likeBound) return;
      btn._likeBound = true;
      var count = Number(btn.dataset.count || 0);
      btn.onclick = function (e) {
        e.preventDefault();
        e.stopPropagation();
        var wasLiked = btn.dataset.liked === '1';
        var nextLiked = !wasLiked;
        var nextCount = Math.max(0, count + (nextLiked ? 1 : -1));
        setLikeButton(btn, nextLiked, nextCount);
        btn.disabled = true;
        api.put('/blog/like/' + btn.dataset.like)
          .then(function () {
            count = nextCount;
            toast(nextLiked ? '已点赞' : '已取消点赞');
          })
          .catch(function (err) {
            setLikeButton(btn, wasLiked, count);
            toast(err.message);
          })
          .then(function () {
            btn.disabled = false;
          });
      };
    });
  }

  function bindCommentLikeButtons(root) {
    root.querySelectorAll('[data-shop-like], [data-profile-like]').forEach(function (btn) {
      if (btn._likeBound) return;
      btn._likeBound = true;
      var commentId = btn.dataset.shopLike || btn.dataset.profileLike;
      var count = Number(btn.dataset.count || 0);
      btn.onclick = function () {
        if (!localStorage.getItem(TOKEN_KEY)) { openLogin(); return; }
        var wasLiked = btn.dataset.liked === '1';
        var nextLiked = !wasLiked;
        var nextCount = Math.max(0, count + (nextLiked ? 1 : -1));
        setLikeButton(btn, nextLiked, nextCount);
        btn.disabled = true;
        api.put('/shop-comments/like/' + commentId)
          .then(function (liked) {
            var finalLiked = !!liked;
            if (finalLiked === nextLiked) {
              count = nextCount;
            } else {
              count = Math.max(0, count + (finalLiked ? 1 : -1));
            }
            setLikeButton(btn, finalLiked, count);
          })
          .catch(function (err) {
            setLikeButton(btn, wasLiked, count);
            toast(err.message);
          })
          .then(function () {
            btn.disabled = false;
          });
      };
    });
  }

  /* ---------------- 登录 ---------------- */
  function openLogin() { $('#loginModal').hidden = false; }
  function closeLogin() { $('#loginModal').hidden = true; }

  function bindLogin() {
    $('#closeLogin').onclick = closeLogin;
    $('#sendCodeBtn').onclick = function () {
      var phone = $('#loginPhone').value.trim();
      if (!/^1\d{10}$/.test(phone)) return toast('请输入 11 位手机号');
      var btn = this;
      btn.disabled = true;
      api.post('/user/code?phone=' + encodeURIComponent(phone))
        .then(function () { toast('验证码已发送，去 IDEA 控制台搜「验证码」'); })
        .catch(function (e) { toast(e.message); })
        .then(function () { setTimeout(function () { btn.disabled = false; }, 3000); });
    };
    $('#doLoginBtn').onclick = function () {
      var phone = $('#loginPhone').value.trim();
      var code = $('#loginCode').value.trim();
      if (!phone || !code) return toast('手机号和验证码都要填');
      api.post('/user/login', { phone: phone, code: code })
        .then(function (token) {
          localStorage.setItem(TOKEN_KEY, token);
          clearMe();
          closeLogin();
          toast('登录成功');
          render();
        })
        .catch(function (e) { toast(e.message); });
    };
  }

  /* ---------------- 首页 ---------------- */
  var homeState = { typeId: 0, name: '', lastId: null, items: [], size: 5, hasMore: true, loading: false };

  function renderHome() {
    loading();
    api.get('/shop-type/list').then(function (types) {
      homeState.typeId = homeState.typeId || (types[0] && types[0].id) || 1;

      var chips = types.map(function (t) {
        return '<button class="type-chip' + (t.id === homeState.typeId ? ' active' : '') +
          '" data-type="' + t.id + '">' + esc(t.name) + '</button>';
      }).join('');

      $('#app').innerHTML =
        '<div class="card">' +
          '<div class="row" style="margin-bottom:8px">' +
            '<input id="searchInput" placeholder="搜索店铺名称" style="flex:1;padding:10px 12px;border:1px solid #eceef1;border-radius:10px;font:inherit">' +
            '<button class="btn primary" id="searchBtn">搜索</button>' +
          '</div>' +
          '<div class="types">' + chips + '</div>' +
        '</div>' +
        '<div id="shopList"><div class="loading">加载中…</div></div>';

      $('#app').querySelectorAll('.type-chip').forEach(function (b) {
        b.onclick = function () {
          homeState.typeId = Number(b.dataset.type);
          homeState.name = '';
          homePager.reset();
          renderHome();
        };
      });
      enableDragScroll($('.types'));

      $('#searchBtn').onclick = function () {
        homeState.name = $('#searchInput').value.trim();
        homePager.reset();
        loadShops();
      };
      $('#searchInput').onkeydown = function (e) { if (e.key === 'Enter') $('#searchBtn').click(); };

      loadShops();
    }).catch(function (e) { empty('加载分类失败：' + e.message); });
  }

  var homePager = createPagedList({
    state: homeState, buttonId: 'moreBtn',
    fetch: function (s) {
      var cursor = s.lastId ? '&lastId=' + s.lastId : '';
      return api.get(s.name
        ? '/shop/of/name?name=' + encodeURIComponent(s.name) + '&size=' + s.size + cursor
        : '/shop/of/type?typeId=' + s.typeId + '&size=' + s.size + cursor);
    },
    render: function (list, append) { paintShops(list, append); },
    onError: function (e) {
      var box = $('#shopList');
      if (box) box.innerHTML = '<div class="empty">加载失败：' + esc(e.message) + '</div>';
    }
  });

  function paintShops(list, append) {
    var box = $('#shopList');
    if (!box) return;
    var html = (list || []).map(function (s) {
      return '<a class="shop" href="#/shop/' + s.id + '">' +
        '<img class="shop-img" src="' + esc(firstImg(s.images)) + '" alt="" data-cover="' + coverSlug(s.typeId) + '" onerror="imgFallback(this)">' +
        '<div class="shop-main">' +
          '<div class="shop-name">' + esc(s.name) + '</div>' +
          '<div class="shop-meta">' +
            '<span class="score">' + (s.score ? (s.score / 10).toFixed(1) : '-') + '分</span>' +
            '<span>¥' + yuan(s.avgPrice) + '/人</span>' +
            '<span>已售 ' + (s.sold || 0) + '</span>' +
          '</div>' +
          '<div class="shop-meta" style="margin-top:6px">' +
            '<span>' + esc(s.area || '') + '</span>' +
            '<span>' + esc(s.openHours || '') + '</span>' +
          '</div>' +
        '</div>' +
      '</a>';
    }).join('') || '<div class="empty">这一带还没有店铺</div>';

    if (append) box.insertAdjacentHTML('beforeend', html); else box.innerHTML = html;
    moreButton(box, {
      id: 'moreBtn', text: '加载更多', margin: '14px 0',
      visible: function () { return homeState.hasMore; },
      onClick: function () { homePager.loadMore(); }
    });
  }

  function loadShops(append) { return homePager.load(!!append); }

  /* ---------------- 店铺详情 ---------------- */
  function renderShop(id) {
    loading();
    var myBlogsP = localStorage.getItem(TOKEN_KEY)
      ? api.get('/shop-comments/my-blogs/' + id).catch(function () { return []; })
      : Promise.resolve([]);
    Promise.all([
      api.get('/shop/' + id),
      api.get('/voucher/list/' + id).catch(function () { return []; }),
      api.get('/shop-comments/of/shop/' + id).catch(function () { return []; }),
      myBlogsP
    ])
      .then(function (r) {
        var shop = r[0], vouchers = r[1] || [], comments = r[2] || [], myBlogs = r[3] || [];
        var commentCount = Math.max(shop.comments || 0, comments.length);
        var noteField = '<div class="form-field"><label for="shopCommentBlog">关联我的笔记（可选）</label>' +
          '<select id="shopCommentBlog"><option value="0">不关联笔记</option>' +
          myBlogs.map(function (b) {
            return '<option value="' + b.id + '">' + esc(b.title || ('笔记 #' + b.id)) + '</option>';
          }).join('') +
          '</select></div>' +
          (myBlogs.length ? '' : '<div class="reply-hint">还没有这家店的笔记，' +
            '<a href="#/blog/new/' + shop.id + '">写一篇</a>，或直接发表不关联笔记的评价。</div>');

        $('#app').innerHTML =
          '<div class="hero"><img src="' + esc(firstImg(shop.images)) + '" alt="" data-cover="' + coverSlug(shop.typeId) + '" onerror="imgFallback(this)"></div>' +
          '<div class="card">' +
            '<div class="h2">' + esc(shop.name) + '</div>' +
            '<div class="shop-meta" style="margin-bottom:6px">' +
              '<span class="score">' + (shop.score ? (shop.score / 10).toFixed(1) : '-') + '分</span>' +
              '<span>¥' + yuan(shop.avgPrice) + '/人</span>' +
              '<span>已售 ' + (shop.sold || 0) + '</span>' +
              '<span id="shopCommentCount">' + commentCount + ' 条评价</span>' +
            '</div>' +
            '<div class="muted">📍 ' + esc((shop.area || '') + ' ' + (shop.address || '')) + '</div>' +
            '<div class="muted" style="margin-top:4px">🕒 ' + esc(shop.openHours || '营业时间未知') + '</div>' +
            '<div style="margin-top:10px"><a class="btn ghost" href="#/blog/new/' + shop.id + '">写该店笔记</a></div>' +
          '</div>' +
          '<div class="card">' +
            '<div class="spread"><div class="h2" style="margin:0">AI 点评摘要</div>' +
            '<button class="btn ghost" id="aiSummaryBtn">生成</button></div>' +
            '<div id="aiSummaryBox" class="muted" style="margin-top:6px">点「生成」让 AI 读一遍评价，总结优点和槽点。</div>' +
          '</div>' +
          '<div class="card"><div class="h2">优惠券</div><div id="voucherBox"></div></div>' +
          '<div class="card" id="shopCommentCard">' +
            '<div class="spread" style="margin-bottom:4px">' +
              '<div class="h2" style="margin:0">店铺评价 <span id="shopCommentTotal">' + comments.length + '</span></div>' +
            '</div>' +
            '<div id="shopCommentList"></div>' +
            '<div class="comment-form">' +
              noteField +
              '<textarea id="shopCommentInput" maxlength="255" placeholder="说说这家店怎么样…"></textarea>' +
              '<div class="spread"><span class="muted" id="shopCommentLen">0/255</span>' +
              '<button class="btn primary" id="shopCommentSubmit">发表评价</button></div>' +
            '</div>' +
          '</div>';

        renderVouchers(vouchers);
        bindShopCommentForm(shop, myBlogs);
        bindAiSummary(shop.id);
        initShopComments(shop.id, comments);
      })
      .catch(function (e) { empty('店铺加载失败：' + e.message); });
  }

  // AI 点评摘要：懒加载，点按钮才请求，避免每次进店都打一次模型
  function bindAiSummary(shopId) {
    var btn = $('#aiSummaryBtn');
    if (!btn) return;
    btn.onclick = function () {
      var box = $('#aiSummaryBox');
      btn.disabled = true;
      btn.textContent = '生成中…';
      box.innerHTML = '<div class="muted">AI 正在阅读评价…</div>';
      api.get('/ai/shop/' + shopId + '/summary').then(function (d) {
        d = d || {};
        var html = '<div style="margin-bottom:6px">' + esc(d.summary || '') + '</div>';
        if ((d.pros || []).length) {
          html += '<div class="muted">优点</div><ul style="margin:2px 0 8px 18px">' +
            d.pros.map(function (p) { return '<li>' + esc(p) + '</li>'; }).join('') + '</ul>';
        }
        if ((d.cons || []).length) {
          html += '<div class="muted">槽点</div><ul style="margin:2px 0 8px 18px">' +
            d.cons.map(function (c) { return '<li>' + esc(c) + '</li>'; }).join('') + '</ul>';
        }
        if (d.fallback) {
          html += '<div class="muted">未接入大模型，按评价统计（共 ' + (d.commentCount || 0) + ' 条）</div>';
        }
        box.innerHTML = html;
        btn.textContent = '重新生成';
      }).catch(function (e) {
        box.innerHTML = '<div class="empty">生成失败：' + esc(e.message) + '</div>';
        btn.textContent = '生成';
      }).then(function () {
        btn.disabled = false;
      });
    };
  }

  function renderShopComments(list, shopId) {
    var box = $('#shopCommentList');
    if (!box) return;
    $('#shopCommentTotal').textContent = (list || []).length;
    if (!list || !list.length) {
      box.innerHTML = '<div class="empty" style="padding:16px 0">还没有评价，来写第一条吧</div>';
      return;
    }
    box.innerHTML = list.map(function (c) {
      var note = c.blogId
        ? '<div class="muted" style="margin-top:4px">来自笔记 ' +
          '<a href="#/blog/' + c.blogId + '">《' + esc(c.blogTitle || ('笔记 #' + c.blogId)) + '》</a></div>'
        : '';
      return '<div class="comment">' +
        '<a href="' + userHref(c.userId) + '">' + avatarHtml(c.icon) + '</a>' +
        '<div class="comment-main">' +
          '<div class="comment-head">' +
            '<a href="' + userHref(c.userId) + '"><b>' + esc(c.nickName || '巷里用户') + '</b></a>' +
            '<span class="muted">' + esc(fmtTime(c.createTime)) + '</span>' +
          '</div>' +
          '<div class="comment-content">' + esc(c.content || '') + '</div>' +
          note +
          '<div class="comment-actions">' +
            '<button class="btn text shop-like' + (c.isLiked ? ' liked' : '') +
              '" data-shop-like="' + c.id +
              '" data-liked="' + (c.isLiked ? '1' : '0') +
              '" data-count="' + (c.liked || 0) + '">♥ ' + (c.liked || 0) + '</button>' +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('');
    bindCommentLikeButtons(box);
  }

  var shopCommentState = { shopId: null, items: [], lastId: null, size: 20, hasMore: false, loading: false };

  function lastItemId(list) {
    list = list || [];
    return list.length ? list[list.length - 1].id : null;
  }

  /** 通用游标分页：统一 lastId / hasMore / 追加 / 按钮文案；渲染交给调用方 */
  function createPagedList(opts) {
    var state = opts.state;
    function load(append) {
      if (state.loading) return Promise.resolve();
      state.loading = true;
      var btn = opts.buttonId ? document.getElementById(opts.buttonId) : null;
      if (btn) btn.textContent = '加载中…';
      return opts.fetch(state).then(function (list) {
        list = list || [];
        state.hasMore = list.length >= state.size;
        state.items = append ? state.items.concat(list) : list;
        if (list.length) state.lastId = opts.cursor ? opts.cursor(list) : list[list.length - 1].id;
        opts.render(list, append, state);
      }).catch(function (e) { opts.onError(e); }).then(function () { state.loading = false; });
    }
    function loadMore() {
      if (state.hasMore && state.lastId && !state.loading) load(true);
    }
    /** 换分类/换店铺/重新登录时清空游标与状态，避免把上一页的 lastId 带进新列表 */
    function reset() {
      state.items = [];
      state.lastId = null;
      state.hasMore = true;
      state.loading = false;
    }
    return { load: load, loadMore: loadMore, reset: reset };
  }

  /** 「加载更多」按钮：先移除旧的再按需追加，避免重复与残留 */
  function moreButton(box, opts) {
    var old = document.getElementById(opts.id);
    if (old) old.remove();
    if (!box || !opts.visible()) return;
    var btn = document.createElement('button');
    btn.id = opts.id; btn.className = 'btn block';
    btn.textContent = opts.text; btn.style.margin = opts.margin;
    btn.onclick = opts.onClick;
    box.appendChild(btn);
  }

  var shopCommentPager = createPagedList({
    state: shopCommentState, buttonId: 'moreShopComments',
    fetch: function (s) {
      return api.get('/shop-comments/of/shop/' + s.shopId + '?size=' + s.size + '&lastId=' + s.lastId);
    },
    render: function () { paintShopComments(); },
    onError: function (e) { toast(e.message); }
  });

  function initShopComments(shopId, firstPage) {
    shopCommentPager.reset();
    shopCommentState.shopId = shopId;
    shopCommentState.items = firstPage || [];
    shopCommentState.lastId = lastItemId(firstPage);
    shopCommentState.hasMore = (firstPage || []).length >= 20;
    paintShopComments();
  }

  function paintShopComments() {
    renderShopComments(shopCommentState.items, shopCommentState.shopId);
    moreButton($('#shopCommentList'), {
      id: 'moreShopComments', text: '加载更多评价', margin: '10px 0',
      visible: function () { return shopCommentState.hasMore; },
      onClick: function () { shopCommentPager.loadMore(); }
    });
  }


  function bindShopCommentForm(shop, myBlogs) {
    var input = $('#shopCommentInput');
    var btn = $('#shopCommentSubmit');
    if (!input || !btn) return;
    input.oninput = function () {
      $('#shopCommentLen').textContent = input.value.length + '/255';
    };
    btn.onclick = function () {
      if (!localStorage.getItem(TOKEN_KEY)) { openLogin(); return; }
      var content = input.value.trim();
      if (!content) return toast('评价内容不能为空');
      var blogId = Number($('#shopCommentBlog').value) || 0;
      btn.disabled = true;
      api.post('/shop-comments', { shopId: shop.id, blogId: blogId, content: content }).then(function () {
        input.value = '';
        $('#shopCommentLen').textContent = '0/255';
        toast('评价成功');
        return api.get('/shop-comments/of/shop/' + shop.id + '?size=20');
      }).then(function (list) {
        initShopComments(shop.id, list);
        $('#shopCommentCount').textContent = list.length + ' 条评价';
      }).catch(function (e) {
        toast(e.message);
      }).then(function () {
        btn.disabled = false;
      });
    };
  }

  function renderVouchers(list) {
    var box = $('#voucherBox');
    if (!box) return;
    if (!list.length) { box.innerHTML = '<div class="muted">这家店暂时没有优惠券</div>'; return; }

    box.innerHTML = list.map(function (v) {
      var isSeckill = v.type === 1;
      var percent = isSeckill ? Math.max(0, Math.min(100, Math.round((v.stock || 0) / 1))) : 100;
      return '<div class="coupon" data-id="' + v.id + '" data-type="' + v.type + '">' +
        '<div class="val">¥' + fenMoney(v.payValue) + '<small>省' + fenMoney((v.actualValue || 0) - (v.payValue || 0)) + '</small></div>' +
        '<div class="info">' +
          '<b>' + esc(v.title || '代金券') + '</b>' +
          '<div class="muted">' + esc(v.subTitle || v.rules || '') + '</div>' +
          (isSeckill
            ? '<div class="progress"><i style="width:' + Math.min(100, percent) + '%"></i></div>' +
              '<div class="muted">剩余 ' + (v.stock || 0) + ' 张 · <span class="countdown" data-end="' + (v.endTime || '') + '">—</span></div>'
            : '<div class="muted">到店出示即可</div>') +
        '</div>' +
        (isSeckill
          ? '<button class="btn primary" data-seckill="' + v.id + '"' + ((v.stock || 0) <= 0 ? ' disabled' : '') + '>' +
            ((v.stock || 0) <= 0 ? '已抢光' : '抢购') + '</button>'
          : '<span class="tag">可用</span>') +
      '</div>';
    }).join('');

    box.querySelectorAll('[data-seckill]').forEach(function (btn) {
      btn.onclick = function () {
        var id = btn.dataset.seckill;
        btn.disabled = true;
        api.post('/voucher-order/seckill/' + id)
          .then(function (orderId) { toast('抢到了！订单号 ' + orderId); })
          .catch(function (e) { toast(e.message); btn.disabled = false; });
      };
    });

    startCountdown(box);
  }

  function startCountdown(root) {
    var nodes = root.querySelectorAll('.countdown');
    if (!nodes.length) return;
    function tick() {
      nodes.forEach(function (n) {
        var end = n.dataset.end;
        if (!end) { n.textContent = ''; return; }
        var left = new Date(end.replace('T', ' ').replace(/-/g, '/')) - new Date();
        if (left <= 0) { n.textContent = '已结束'; return; }
        var d = Math.floor(left / 86400000), h = Math.floor(left % 86400000 / 3600000),
            m = Math.floor(left % 3600000 / 60000), s = Math.floor(left % 60000 / 1000);
        n.textContent = (d ? d + '天' : '') + ('0' + h).slice(-2) + ':' + ('0' + m).slice(-2) + ':' + ('0' + s).slice(-2) + ' 后结束';
      });
    }
    tick();
    clearInterval(window._cdTimer);
    window._cdTimer = setInterval(tick, 1000);
  }

  /* ---------------- 笔记 ---------------- */
  var blogState = { tab: 'hot' };

  function renderBlog() {
    loading();
    $('#app').innerHTML =
      '<div class="tabs">' +
        '<button data-tab="hot" class="' + (blogState.tab === 'hot' ? 'active' : '') + '">热门</button>' +
        '<button data-tab="follow" class="' + (blogState.tab === 'follow' ? 'active' : '') + '">关注</button>' +
        '<button data-tab="me" class="' + (blogState.tab === 'me' ? 'active' : '') + '">我的</button>' +
      '</div>' +
      '<div id="blogList"><div class="loading">加载中…</div></div>';

    $('#app').querySelectorAll('.tabs button').forEach(function (b) {
      b.onclick = function () { blogState.tab = b.dataset.tab; renderBlog(); };
    });

    var path = blogState.tab === 'hot' ? '/blog/hot?current=1'
             : blogState.tab === 'follow' ? '/blog/of/follow?lastId=' + Date.now()
             : '/blog/of/me?current=1';

    api.get(path).then(function (data) {
      var list = (data && data.list) ? data.list : (data || []);
      var box = $('#blogList');
      if (!list.length) { box.innerHTML = '<div class="empty">还没有笔记</div>'; return; }
      box.innerHTML = list.map(blogCard).join('');
      bindBlog(box);
    }).catch(function (e) {
      $('#blogList').innerHTML = '<div class="empty">加载失败：' + esc(e.message) + '</div>';
    });
  }

  function blogCard(b) {
    var imgs = b.images ? String(b.images).split(',').filter(Boolean) : [];
    return '<div class="blog" data-blog="' + b.id + '">' +
      '<div class="blog-head">' +
        '<a href="' + userHref(b.userId) + '">' + avatarHtml(b.icon) + '</a>' +
        '<div><a class="blog-title" href="' + userHref(b.userId) + '">' + esc(b.name || '匿名用户') + '</a>' +
        '<div class="muted">' + esc(fmtTime(b.createTime)) + '</div></div>' +
      '</div>' +
      (b.title ? '<div class="blog-body" style="color:#1f2329;font-weight:600">' + esc(b.title) + '</div>' : '') +
      (imgs.length ? '<div class="blog-imgs">' + imgs.map(function (u) {
        return '<img src="' + esc(u) + '" alt="" data-cover="blog" onerror="imgFallback(this)">';
      }).join('') + '</div>' : '') +
      '<div class="blog-body">' + esc((b.content || '').slice(0, 120)) + '</div>' +
      '<div class="blog-foot">' +
        '<button class="' + (b.isLike ? 'liked' : '') + '" data-like="' + b.id +
          '" data-liked="' + (b.isLike ? '1' : '0') +
          '" data-count="' + (b.liked || 0) + '">♥ ' + (b.liked || 0) + '</button>' +
        '<a href="#/blog/' + b.id + '" title="查看评论">💬 ' + (b.comments || 0) + '</a>' +
        '<a href="#/blog/' + b.id + '" style="margin-left:auto">查看</a>' +
      '</div>' +
    '</div>';
  }

  function bindBlog(root) {
    bindBlogLikeButtons(root);
  }

  function renderBlogNew(shopId) {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    Promise.all([api.get('/shop/' + shopId), getMe()]).then(function (r) {
      var shop = r[0], me = r[1];
      if (!me) { renderLoginPrompt(); return; }
      $('#app').innerHTML =
        '<div class="card">' +
          '<div class="spread" style="margin-bottom:12px">' +
            '<div class="h2" style="margin:0">写笔记</div>' +
            '<a class="muted" href="#/shop/' + shop.id + '">返回店铺 ›</a>' +
          '</div>' +
          '<div class="muted" style="margin-bottom:12px">关联店铺：' + esc(shop.name) + '</div>' +
          '<div class="form-field"><label for="aiKeywords">AI 关键词（可选）</label>' +
            '<input id="aiKeywords" maxlength="60" placeholder="例如：适合带娃、人均不贵"></div>' +
          '<button class="btn ghost block" id="aiDraftBtn" style="margin-bottom:12px">AI 帮我写</button>' +
          '<div class="form-field"><label for="newBlogTitle">标题</label>' +
            '<input id="newBlogTitle" maxlength="80" placeholder="例如：周末去了这家店"></div>' +
          '<div class="form-field"><label for="newBlogContent">正文</label>' +
            '<textarea id="newBlogContent" maxlength="2048" placeholder="写点探店感受…"></textarea></div>' +
          '<button class="btn primary block" id="saveBlogBtn">发布笔记</button>' +
        '</div>';

      $('#saveBlogBtn').onclick = function () {
        var title = $('#newBlogTitle').value.trim();
        var content = $('#newBlogContent').value.trim();
        if (!title) return toast('标题不能为空');
        if (!content) return toast('正文不能为空');
        var btn = this;
        btn.disabled = true;
        api.post('/blog', {
          shopId: Number(shop.id),
          title: title,
          content: content,
          images: firstImg(shop.images) || ''
        }).then(function () {
          toast('笔记已发布');
          location.hash = '#/shop/' + shop.id;
        }).catch(function (e) {
          toast(e.message);
        }).then(function () {
          btn.disabled = false;
        });
      };

      $('#aiDraftBtn').onclick = function () {
        var btn = this;
        btn.disabled = true;
        btn.textContent = 'AI 正在写…';
        api.post('/ai/blog/draft', {
          shopId: Number(shop.id),
          keywords: ($('#aiKeywords').value || '').trim(),
          style: '轻松'
        }).then(function (d) {
          d = d || {};
          if (d.title) $('#newBlogTitle').value = d.title;
          if (d.content) $('#newBlogContent').value = d.content;
          toast(d.fallback ? (d.note || '已用模板生成') : 'AI 已生成，可继续修改');
        }).catch(function (e) {
          toast('生成失败：' + e.message);
        }).then(function () {
          btn.disabled = false;
          btn.textContent = 'AI 帮我写';
        });
      };
    }).catch(function (e) {
      empty('加载店铺失败：' + e.message);
    });
  }

  function renderBlogDetail(id) {
    replyTarget = null;
    loading();
    Promise.all([
      api.get('/blog/' + id),
      api.get('/blog-comments/of/blog/' + id).catch(function () { return []; })
    ]).then(function (r) {
      var b = r[0], comments = r[1] || [];
      var imgs = b.images ? String(b.images).split(',').filter(Boolean) : [];
      $('#app').innerHTML =
        '<div class="card">' +
          '<div class="row" style="margin-bottom:10px">' +
            '<a href="' + userHref(b.userId) + '">' + avatarHtml(b.icon) + '</a>' +
            '<div style="flex:1;min-width:0">' +
              '<a class="blog-title" href="' + userHref(b.userId) + '">' + esc(b.name || '') + '</a>' +
              '<div class="muted">' + esc(fmtTime(b.createTime)) + '</div>' +
            '</div>' +
            '<button class="btn ghost" id="authorFollow" style="display:none">关注</button>' +
          '</div>' +
          (b.title ? '<div class="h2">' + esc(b.title) + '</div>' : '') +
          '<div style="white-space:pre-wrap;color:#374151">' + esc(b.content || '') + '</div>' +
          (imgs.length ? '<div class="blog-imgs" style="padding:10px 0 0">' + imgs.map(function (u) {
            return '<img src="' + esc(u) + '" alt="">';
          }).join('') + '</div>' : '') +
          '<div class="blog-foot" style="margin-top:10px;border-top:1px solid #eceef1">' +
            '<button data-like="' + b.id +
              '" data-liked="' + (b.isLike ? '1' : '0') +
              '" data-count="' + (b.liked || 0) + '">♥ ' + (b.liked || 0) + '</button>' +
            '<button id="goComments">💬 评论</button>' +
            '<a href="#/blog" style="margin-left:auto">返回列表</a>' +
          '</div>' +
        '</div>' +
        '<div class="card" id="commentCard">' +
          '<div class="spread" style="margin-bottom:4px">' +
            '<div class="h2" style="margin:0">评论 <span id="commentTotal">' + (b.comments || 0) + '</span></div>' +
          '</div>' +
          '<div id="commentList"><div class="loading">加载中…</div></div>' +
          '<div class="comment-form">' +
            '<div class="reply-hint" id="replyHint" hidden></div>' +
            '<textarea id="commentInput" maxlength="255" placeholder="说点什么…"></textarea>' +
            '<div class="spread"><span class="muted" id="commentLen">0/255</span>' +
            '<button class="btn primary" id="commentSubmit">发表评论</button></div>' +
          '</div>' +
        '</div>';

      bindBlog($('#app'));
      bindAuthorFollow(b);
      initComments(b.id, comments);
      bindCommentForm(b);
      $('#goComments').onclick = function () {
        $('#commentCard').scrollIntoView({ behavior: 'smooth', block: 'start' });
      };
    }).catch(function (e) { empty('笔记加载失败：' + e.message); });
  }

  function bindAuthorFollow(b) {
    var btn = $('#authorFollow');
    if (!btn) return;
    getMe().then(function (me) {
      if (me && me.id === b.userId) return;
      btn.style.display = '';
      if (!me) {
        // 未登录也把按钮露出来，点击直接拉起登录框
        btn.onclick = openLogin;
        return;
      }
      api.put('/follow/or/not/' + b.userId).then(function (following) {
        setFollowBtn(btn, !!following);
        btn.onclick = function () { toggleFollow(b.userId, btn); };
      }).catch(function () {});
    });
  }

  function commentNode(c, rootId) {
    var root = rootId || c.id;
    var replies = (c.replies || []).map(function (r) { return commentNode(r, root); }).join('');
    return '<div class="comment" data-comment="' + c.id + '">' +
      '<a href="' + userHref(c.userId) + '">' + avatarHtml(c.icon) + '</a>' +
      '<div class="comment-main">' +
        '<div class="comment-head">' +
          '<a href="' + userHref(c.userId) + '"><b>' + esc(c.nickName || '巷里用户') + '</b></a>' +
          '<span class="muted">' + esc(fmtTime(c.createTime)) + '</span>' +
        '</div>' +
        '<div class="comment-content">' +
          (c.answerName ? '<span class="muted">回复 @' + esc(c.answerName) + '：</span>' : '') +
          esc(c.content || '') +
        '</div>' +
        '<div class="comment-actions">' +
          '<button class="btn text" data-reply="' + c.id + '" data-parent="' + root +
            '" data-name="' + esc(c.nickName || '') + '">回复</button>' +
          '<span class="muted">♥ ' + (c.liked || 0) + '</span>' +
        '</div>' +
        (replies ? '<div class="replies">' + replies + '</div>' : '') +
      '</div>' +
    '</div>';
  }

  var commentState = { blogId: null, items: [], lastId: null, size: 20, hasMore: false, loading: false };

  var commentPager = createPagedList({
    state: commentState, buttonId: 'moreComments',
    fetch: function (s) {
      return api.get('/blog-comments/of/blog/' + s.blogId + '?size=' + s.size + '&lastId=' + s.lastId);
    },
    render: function () { paintComments(); },
    onError: function (e) { toast(e.message); }
  });

  function initComments(blogId, firstPage) {
    commentPager.reset();
    commentState.blogId = blogId;
    commentState.items = firstPage || [];
    commentState.lastId = lastItemId(firstPage);
    commentState.hasMore = (firstPage || []).length >= 20;
    paintComments();
  }

  function paintComments() {
    renderComments(commentState.items);
    moreButton($('#commentList'), {
      id: 'moreComments', text: '加载更多评论', margin: '12px 0',
      visible: function () { return commentState.hasMore; },
      onClick: function () { commentPager.loadMore(); }
    });
  }


  function renderComments(list) {
    var box = $('#commentList');
    if (!box) return;

    if (!list || !list.length) {
      box.innerHTML = '<div class="empty" style="padding:20px 0">还没有评论，来抢沙发</div>';
      return;
    }
    box.innerHTML = list.map(function (c) { return commentNode(c); }).join('');
    box.querySelectorAll('[data-reply]').forEach(function (btn) {
      btn.onclick = function () {
        replyTarget = {
          parentId: Number(btn.dataset.parent),
          answerId: Number(btn.dataset.reply),
          name: btn.dataset.name
        };
        var hint = $('#replyHint');
        hint.hidden = false;
        hint.innerHTML = '回复 @' + esc(replyTarget.name) +
          ' <button class="btn text" id="cancelReply">取消</button>';
        $('#cancelReply').onclick = clearReplyTarget;
        $('#commentInput').focus();
      };
    });
  }

  function clearReplyTarget() {
    replyTarget = null;
    var hint = $('#replyHint');
    if (hint) {
      hint.hidden = true;
      hint.innerHTML = '';
    }
  }

  function bindCommentForm(b) {
    var input = $('#commentInput');
    var btn = $('#commentSubmit');
    if (!input || !btn) return;

    input.oninput = function () {
      $('#commentLen').textContent = input.value.length + '/255';
    };
    btn.onclick = function () {
      var content = input.value.trim();
      if (!content) return toast('评论内容不能为空');
      var body = { blogId: b.id, content: content };
      if (replyTarget) {
        body.parentId = replyTarget.parentId;
        body.answerId = replyTarget.answerId;
      }
      btn.disabled = true;
      api.post('/blog-comments', body).then(function () {
        input.value = '';
        $('#commentLen').textContent = '0/255';
        clearReplyTarget();
        toast('评论成功');
        return api.get('/blog-comments/of/blog/' + b.id + '?size=20');
      }).then(function (list) {
        initComments(b.id, list);
      }).catch(function (e) {
        toast(e.message);
      }).then(function () {
        btn.disabled = false;
      });
    };
  }

  /* ---------------- 我的 ---------------- */
  /* ---------------- 我的订单 ---------------- */
  var orderState = { items: [], lastId: null, size: 10, hasMore: false, loading: false };

  function renderOrders() {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    $('#app').innerHTML =
      '<div class="card">' +
        '<div class="spread" style="margin-bottom:8px">' +
          '<div class="h2" style="margin:0">我的订单</div>' +
          '<a class="muted" href="#/me">返回 ›</a>' +
        '</div>' +
        '<div class="muted" id="orderBalance" style="margin-bottom:8px">余额加载中…</div>' +
        '<div id="orderList"><div class="loading">加载中…</div></div>' +
      '</div>';
    orderPager.reset();
    loadOrders(false);
    loadBalance();
  }

  /** 余额单独查库：登录态里的哈希不会随余额变化而更新 */
  function loadBalance() {
    api.get('/user/balance').then(function (fen) {
      var el = $('#orderBalance');
      if (el) el.textContent = '账户余额：¥' + fen2yuan(fen || 0);
    }).catch(function () {
      var el = $('#orderBalance');
      if (el) el.textContent = '';
    });
  }

  var orderPager = createPagedList({
    state: orderState, buttonId: 'moreOrders',
    fetch: function (s) {
      return api.get('/voucher-order/my?size=' + s.size + (s.lastId ? '&lastId=' + s.lastId : ''));
    },
    render: function () { paintOrders(); },
    onError: function (e) {
      var box = $('#orderList');
      if (box) box.innerHTML = '<div class="empty">加载失败：' + esc(e.message) + '</div>';
    }
  });

  function loadOrders(append) { return orderPager.load(!!append); }

  function paintOrders() {
    var box = $('#orderList');
    if (!box) return;
    if (!orderState.items.length) {
      box.innerHTML = '<div class="empty" style="padding:20px 0">还没有订单，去店铺里抢一张券吧</div>';
      return;
    }
    box.innerHTML = orderState.items.map(function (o) {
      var actions = '';
      if (o.status === 1) {
        actions = '<div class="comment-actions">' +
            '<button class="btn text" data-pay="' + o.id + '">去支付</button>' +
            '<button class="btn text" data-cancel="' + o.id + '">取消订单</button>' +
          '</div>';
      } else if (o.status === 2) {
        actions = '<div class="comment-actions">' +
            '<button class="btn text" data-use="' + o.id + '">核销</button>' +
            '<button class="btn text" data-refund="' + o.id + '">申请退款</button>' +
          '</div>';
      } else if (o.status === 5) {
        actions = '<div class="muted" style="margin-top:4px">退款处理中，稍后刷新查看</div>';
      }
      return '<div class="comment" style="align-items:flex-start">' +
        '<div class="comment-main">' +
          '<div class="comment-head">' +
            '<b>' + esc(o.voucherTitle || ('券 #' + o.voucherId)) + '</b>' +
            '<span class="muted">' + esc(o.statusText || '') + '</span>' +
          '</div>' +
          '<div class="muted">订单号 ' + esc(String(o.id)) + ' · ' + esc(fmtTime(o.createTime)) + '</div>' +
          (o.actualValue ? '<div class="muted">抵扣 ¥' + fen2yuan(o.actualValue) +
            (o.payValue ? ' · 实付 ¥' + fen2yuan(o.payValue) : '') + '</div>' : '') +
          actions +
        '</div>' +
      '</div>';
    }).join('') +
      (orderState.hasMore ? '<button class="btn block" id="moreOrders" style="margin:10px 0">加载更多</button>' : '');

    box.querySelectorAll('[data-pay]').forEach(function (btn) {
      btn.onclick = function () { orderAction(btn.dataset.pay, 'pay'); };
    });
    box.querySelectorAll('[data-cancel]').forEach(function (btn) {
      btn.onclick = function () { orderAction(btn.dataset.cancel, 'cancel'); };
    });
    box.querySelectorAll('[data-use]').forEach(function (btn) {
      btn.onclick = function () { orderAction(btn.dataset.use, 'use'); };
    });
    box.querySelectorAll('[data-refund]').forEach(function (btn) {
      btn.onclick = function () { orderAction(btn.dataset.refund, 'refund'); };
    });
    var more = document.getElementById('moreOrders');
    if (more) more.onclick = function () { more.textContent = '加载中…'; loadOrders(true); };
  }

  var ORDER_ACTION_TEXT = {
    pay: '支付成功',
    cancel: '订单已取消',
    use: '核销成功',
    refund: '已提交退款申请'
  };

  function orderAction(orderId, action) {
    api.post('/voucher-order/' + orderId + '/' + action, {}).then(function () {
      toast(ORDER_ACTION_TEXT[action] || '操作成功');
      loadOrders(false);
      loadBalance();
      // 退款是异步的，几秒后自动刷新一次
      if (action === 'refund') {
        setTimeout(function () { loadOrders(false); loadBalance(); }, 12000);
      }
    }).catch(function (e) {
      toast(e.message);
    });
  }

  function renderMe() {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    getMe(true).then(function (me) {
      if (!me) { renderLoginPrompt(); return; }
      Promise.all([
        api.get('/user/info/' + me.id).catch(function () { return {}; }),
        api.get('/blog/of/me?current=1').catch(function () { return []; })
      ]).then(function (r) {
        var info = r[0] || {}, blogs = r[1] || [];
        $('#app').innerHTML =
          '<div class="card">' +
            '<div class="me-head">' +
              avatarHtml(me.icon, 'me-avatar') +
              '<div style="flex:1;min-width:0">' +
                '<div class="me-name">' + esc(me.nickName || '巷里用户') + '</div>' +
                '<div class="muted">ID ' + esc(me.id) + (info.city ? ' · ' + esc(info.city) : '') + '</div>' +
              '</div>' +
              '<a class="btn ghost" href="#/me/edit">编辑资料</a>' +
            '</div>' +
            '<div class="profile-bio">' + esc(info.introduce || '这个人很懒，还没有写介绍。') + '</div>' +
            '<div class="stats">' +
              '<a href="#/follows/' + me.id + '"><b>' + (info.fans || 0) + '</b><span>粉丝</span></a>' +
              '<a href="#/fans/' + me.id + '"><b>' + (info.followee || 0) + '</b><span>关注</span></a>' +
              '<span><b>' + (info.level == null ? 0 : info.level) + '</b><span>等级</span></span>' +
            '</div>' +
          '</div>' +
          '<div class="card">' +
            '<div class="sign">' +
              '<div><div class="h3">每日签到</div><div class="muted" id="signCount">已连续签到 — 天</div></div>' +
              '<button class="btn primary" id="signBtn">签到</button>' +
            '</div>' +
          '</div>' +
          '<div class="card">' +
            '<a class="list-item" href="#/user/' + me.id + '"><span>个人主页 / 我的评论</span><span class="muted">查看 ›</span></a>' +
            '<a class="list-item" href="#/follows/' + me.id + '"><span>我的关注</span><span class="muted">' + (info.followee || 0) + ' 人 ›</span></a>' +
            '<a class="list-item" href="#/fans/' + me.id + '"><span>我的粉丝</span><span class="muted">' + (info.fans || 0) + ' 人 ›</span></a>' +
            '<a class="list-item" href="#/blog" id="goMyBlogs"><span>我的笔记</span><span class="muted">最近 ' + blogs.length + ' 篇 ›</span></a>' +
            '<a class="list-item" href="#/orders"><span>我的订单</span><span class="muted">查看 ›</span></a>' +
            '<div class="list-item"><span>退出登录</span><button class="btn text" id="logoutBtn">退出</button></div>' +
          '</div>';

        $('#goMyBlogs').onclick = function () { blogState.tab = 'me'; };

        api.post('/user/sign/count').then(function (c) {
          $('#signCount').textContent = '已连续签到 ' + (c || 0) + ' 天';
        }).catch(function () {});

        $('#signBtn').onclick = function () {
          api.post('/user/sign').then(function () {
            toast('签到成功');
            return api.post('/user/sign/count');
          }).then(function (c) {
            $('#signCount').textContent = '已连续签到 ' + (c || 0) + ' 天';
          }).catch(function (e) { toast(e.message); });
        };

        $('#logoutBtn').onclick = function () {
          api.post('/user/logout').catch(function () {}).then(function () {
            localStorage.removeItem(TOKEN_KEY);
            clearMe();
            toast('已退出');
            render();
          });
        };
      }).catch(function (e) {
        empty('加载失败：' + e.message);
      });
    });
  }

  /* ---------------- 用户主页 / 关注列表 ---------------- */
  function renderUser(id) {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    Promise.all([
      api.get('/user/' + id),
      api.get('/user/info/' + id).catch(function () { return {}; }),
      api.get('/blog/of/user?current=1&id=' + id).catch(function () { return []; }),
      api.get('/blog-comments/of/user/' + id).catch(function () { return []; })
    ]).then(function (r) {
      var u = r[0], info = r[1] || {}, blogs = r[2] || [], comments = r[3] || [];
      if (!u || !u.id) { empty('用户不存在'); return; }

      getMe().then(function (me) {
        var isSelf = me && me.id === u.id;
        var commonP = (me && !isSelf)
          ? api.get('/follow/common/' + id).catch(function () { return []; })
          : Promise.resolve([]);
        var followP = (me && !isSelf)
          ? api.put('/follow/or/not/' + id).catch(function () { return false; })
          : Promise.resolve(false);
        Promise.all([commonP, followP]).then(function (x) {
          var commons = x[0] || [], following = !!x[1];
          var html =
            '<div class="card">' +
              '<div class="profile-head">' +
                avatarHtml(u.icon, 'profile-avatar') +
                '<div class="profile-main">' +
                  '<div class="profile-name">' + esc(u.nickName || '巷里用户') + '</div>' +
                  '<div class="muted">ID ' + esc(u.id) + (info.city ? ' · ' + esc(info.city) : '') + '</div>' +
                '</div>' +
                (isSelf
                  ? '<a class="btn ghost" href="#/me/edit">编辑</a>'
                  : '<button class="btn ' + (following ? 'ghost' : 'primary') +
                    '" id="profileFollow" data-following="' + (following ? '1' : '0') + '">' +
                    (following ? '已关注' : '关注') + '</button>') +
              '</div>' +
              '<div class="profile-bio">' + esc(info.introduce || '这个人很懒，还没有写介绍。') + '</div>' +
              '<div class="stats">' +
                '<a href="#/follows/' + u.id + '"><b>' + (info.fans || 0) + '</b><span>粉丝</span></a>' +
                '<a href="#/fans/' + u.id + '"><b>' + (info.followee || 0) + '</b><span>关注</span></a>' +
                '<span><b>' + (info.level == null ? 0 : info.level) + '</b><span>等级</span></span>' +
              '</div>' +
            '</div>';

          if (commons.length) {
            html += '<div class="card"><div class="h2">共同关注</div><div class="common-users">' +
              commons.map(function (cu) {
                return '<a class="common-user" href="' + userHref(cu.id) + '">' +
                  avatarHtml(cu.icon) + esc(cu.nickName || '用户') + '</a>';
              }).join('') + '</div></div>';
          }

          html += '<div class="card"><div class="h2">TA 的笔记</div><div id="userBlogList"></div></div>';
          html += '<div class="card"><div class="h2">TA 的评论</div><div id="userCommentList"></div></div>';
          $('#app').innerHTML = html;

          var box = $('#userBlogList');
          if (!blogs.length) {
            box.innerHTML = '<div class="empty">还没有发布笔记</div>';
          } else {
            box.innerHTML = blogs.map(blogCard).join('');
            bindBlog(box);
          }
          renderUserComments(comments, u.id);

          var fb = $('#profileFollow');
          if (fb) fb.onclick = function () { toggleFollow(u.id, fb); };
        });
      });
    }).catch(function (e) {
      empty('用户主页加载失败：' + e.message);
    });
  }

  function renderUserComments(list, userId) {
    var box = $('#userCommentList');
    if (!box) return;
    if (!list || !list.length) {
      box.innerHTML = '<div class="empty">还没有发表过评论</div>';
      return;
    }
    box.innerHTML = list.map(function (c) {
      var context = [];
      if (c.shopName) {
        context.push('<a href="#/shop/' + c.shopId + '">' + esc(c.shopName) + '</a>');
      }
      if (c.blogId) {
        context.push('<a href="#/blog/' + c.blogId + '">《' +
          esc(c.blogTitle || ('笔记 #' + c.blogId)) + '》</a>');
      }
      return '<div class="comment">' +
        '<a href="' + userHref(c.userId) + '">' + avatarHtml(c.icon) + '</a>' +
        '<div class="comment-main">' +
          '<div class="comment-head">' +
            '<a href="' + userHref(c.userId) + '"><b>' + esc(c.nickName || '巷里用户') + '</b></a>' +
            '<span class="muted">' + esc(fmtTime(c.createTime)) + '</span>' +
          '</div>' +
          '<div class="comment-content">' + esc(c.content || '') + '</div>' +
          '<div class="comment-actions">' +
            (context.length ? '<span class="muted">' + context.join(' · ') + '</span>' : '') +
            '<button class="btn text shop-like' + (c.isLiked ? ' liked' : '') +
              '" data-profile-like="' + c.id +
              '" data-liked="' + (c.isLiked ? '1' : '0') +
              '" data-count="' + (c.liked || 0) + '">♥ ' + (c.liked || 0) + '</button>' +
          '</div>' +
        '</div>' +
      '</div>';
    }).join('');
    bindCommentLikeButtons(box);
  }

  function renderFollowList(id, type) {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    var isFans = type === 'fans';
    var url = (isFans ? '/follow/fans/' : '/follow/follows/') + id;
    var PAGE = 20;
    // keyset 游标：null 表示第一页，之后是后端返回的 "yyyy-MM-dd HH:mm:ss_id"
    var cursor = null;

    $('#app').innerHTML =
      '<div class="card">' +
        '<div class="spread" style="margin-bottom:4px">' +
          '<div class="h2" style="margin:0">' + (isFans ? '粉丝' : '关注') + '</div>' +
          '<a class="muted" href="#/user/' + id + '">返回主页 ›</a>' +
        '</div>' +
        '<div id="userList"></div>' +
      '</div>';

    var box = document.getElementById('userList');

    function dropMore() {
      var b = document.getElementById('moreUsers');
      if (b) b.remove();
    }

    // 后端 keyset 分页：翻到第几页都是走索引，不会因为页码大而变慢
    function load(append) {
      dropMore();
      var q = url + '?size=' + PAGE;
      if (cursor) {
        var parts = cursor.split('_');
        q += '&lastTime=' + encodeURIComponent(parts[0]) + '&lastId=' + parts[1];
      }
      api.get(q).then(function (res) {
        res = res || {};
        var list = res.records || [];
        var html = list.length ? userRows(list) : '';
        if (append) {
          box.insertAdjacentHTML('beforeend', html);
        } else {
          box.innerHTML = html || '<div class="empty">' + (isFans ? '还没有粉丝' : '还没有关注任何人') + '</div>';
        }
        cursor = res.hasMore ? res.nextCursor : null;
        if (cursor) {
          var btn = document.createElement('button');
          btn.id = 'moreUsers';
          btn.className = 'btn block';
          btn.textContent = '加载更多';
          btn.style.margin = '14px 0';
          btn.onclick = function () { btn.textContent = '加载中…'; load(true); };
          box.appendChild(btn);
        }
      }).catch(function (e) {
        box.innerHTML = '<div class="empty">加载失败：' + e.message + '</div>';
      });
    }

    load(false);
  }

  /* ---------------- 编辑资料 ---------------- */
  function renderEditProfile() {
    if (!localStorage.getItem(TOKEN_KEY)) {
      renderLoginPrompt();
      return;
    }
    loading();
    getMe(true).then(function (me) {
      if (!me) { renderLoginPrompt(); return; }
      api.get('/user/info/' + me.id).catch(function () { return {}; }).then(function (info) {
        info = info || {};
        $('#app').innerHTML =
          '<div class="card">' +
            '<div class="spread" style="margin-bottom:12px">' +
              '<div class="h2" style="margin:0">编辑资料</div>' +
              '<a class="muted" href="#/me">返回 ›</a>' +
            '</div>' +
            '<div class="form-field"><label for="editNick">昵称</label>' +
              '<input id="editNick" maxlength="32" value="' + esc(me.nickName || '') + '"></div>' +
            '<div class="form-field"><label for="editCity">城市</label>' +
              '<input id="editCity" maxlength="64" value="' + esc(info.city || '') + '"></div>' +
            '<div class="form-field"><label for="editIntro">个人介绍</label>' +
              '<textarea id="editIntro" maxlength="128">' + esc(info.introduce || '') + '</textarea></div>' +
            '<div class="form-field"><label for="editGender">性别</label>' +
              '<select id="editGender">' +
                '<option value="0"' + (!info.gender ? ' selected' : '') + '>男</option>' +
                '<option value="1"' + (info.gender ? ' selected' : '') + '>女</option>' +
              '</select></div>' +
            '<div class="form-field"><label for="editBirthday">生日</label>' +
              '<input id="editBirthday" type="date" value="' + esc(info.birthday || '') + '"></div>' +
            '<button class="btn primary block" id="saveProfile">保存</button>' +
          '</div>';

        $('#saveProfile').onclick = function () {
          var nickName = $('#editNick').value.trim();
          if (!nickName) return toast('昵称不能为空');
          var birthday = $('#editBirthday').value || null;
          var gender = $('#editGender').value === '1';
          var btn = this;
          btn.disabled = true;
          Promise.all([
            api.put('/user/profile', { nickName: nickName }),
            api.put('/user/info', {
              city: $('#editCity').value.trim(),
              introduce: $('#editIntro').value.trim(),
              gender: gender,
              birthday: birthday
            })
          ]).then(function () {
            clearMe();
            toast('保存成功');
            location.hash = '#/me';
          }).catch(function (e) {
            toast(e.message);
          }).then(function () {
            btn.disabled = false;
          });
        };
      });
    });
  }

  /* ---------------- AI 助手小窗 ---------------- */
  var aiHistory = [];
  var aiBusy = false;
  /** 服务端会话 id：首次发消息时生成，点「新对话」后重置 */
  var aiConversationId = null;

  function initAiWidget() {
    if (document.getElementById('aiFab')) return;

    var fab = document.createElement('button');
    fab.id = 'aiFab';
    fab.className = 'ai-fab';
    fab.type = 'button';
    fab.textContent = 'AI';
    fab.title = 'AI 助手';

    var panel = document.createElement('div');
    panel.id = 'aiPanel';
    panel.className = 'ai-panel';
    panel.hidden = true;
    panel.innerHTML =
      '<div class="ai-head">' +
        '<div class="row" style="gap:6px"><b>巷里助手</b>' +
        '<button id="aiNew" type="button" title="开始新对话" style="border:none;background:transparent;color:#f97316;cursor:pointer;font-size:12px;padding:0">新对话</button>' +
        '<span class="ai-badge" id="aiBadge">…</span></div>' +
        '<button class="ai-close" id="aiClose" type="button" title="收起">×</button>' +
      '</div>' +
      '<div class="ai-msgs" id="aiMsgs"></div>' +
      '<div class="ai-input">' +
        '<input id="aiText" maxlength="300" placeholder="问问这家店值不值得去…">' +
        '<button id="aiSend" type="button">发送</button>' +
      '</div>';

    document.body.appendChild(fab);
    document.body.appendChild(panel);

    fab.onclick = function () {
      panel.hidden = !panel.hidden;
      if (!panel.hidden) {
        ensureAiGreeting();
        document.getElementById('aiText').focus();
      }
    };
    document.getElementById('aiClose').onclick = function () { panel.hidden = true; };
    document.getElementById('aiNew').onclick = function () {
      aiHistory = [];
      aiConversationId = null;
      var box = document.getElementById('aiMsgs');
      if (box) box.innerHTML = '';
      ensureAiGreeting();
    };
    document.getElementById('aiSend').onclick = sendAiMessage;
    document.getElementById('aiText').addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendAiMessage(); }
    });
    // 点回复里的店铺链接后收起小窗，直接看跳转后的页面
    document.getElementById('aiMsgs').addEventListener('click', function (e) {
      var t = e.target;
      if (t && t.tagName === 'A' && (t.getAttribute('href') || '').indexOf('#/') === 0) {
        panel.hidden = true;
      }
    });

    // 只拿「在线/演示」状态，不涉及任何 Key
    api.get('/ai/status').then(function (s) {
      var live = s && s.mode === 'live';
      document.getElementById('aiBadge').textContent = live ? '在线' : '演示';
    }).catch(function () {
      document.getElementById('aiBadge').textContent = '演示';
    });
  }

  /** 当前是否在某家店铺页，带上店铺 id 让助手知道用户在看哪家店 */
  function aiCurrentShopId() {
    var m = /^#\/shop\/(\d+)/.exec(location.hash);
    return m ? Number(m[1]) : null;
  }

  function appendAiMsg(role, text) {
    var box = document.getElementById('aiMsgs');
    var div = document.createElement('div');
    div.className = 'ai-msg ' + role;
    div.textContent = text;
    box.appendChild(div);
    box.scrollTop = box.scrollHeight;
    return div;
  }

  function ensureAiGreeting() {
    var box = document.getElementById('aiMsgs');
    if (box.childElementCount) return;
    appendAiMsg('bot', '你好，我是巷里的探店助手。可以问我现在看的这家店值不值得去，或者附近有什么好吃的。');
  }

  /**
   * 渲染回复：把回复里出现的店名替换成可点击链接，并在气泡下方补一排快捷入口。
   * 用 DOM 节点拼接而不是 innerHTML，避免店名里的特殊字符引发转义/XSS 问题。
   */
  var AI_ROUTE_LABEL = { SIMPLE: '简单回答', AGENT: '单 Agent 循环', PLAN_EXECUTE: 'Plan-And-Execute' };

  /** 在回复气泡底部标出实际走的分流路径（简单回答不标，避免噪音） */
  function appendAiRoute(bubble, route, steps) {
    if (!route || route === 'SIMPLE') return;
    var tag = document.createElement('div');
    tag.className = 'ai-route';
    var n = (steps && steps.length) ? steps.length : 0;
    tag.textContent = '路径：' + (AI_ROUTE_LABEL[route] || route) + (n ? '（' + n + ' 步）' : '');
    bubble.appendChild(tag);
  }
  function renderAiReply(bubble, text, links) {
    bubble.classList.remove('typing');
    bubble.textContent = '';
    text = String(text || '').replace(/\*\*/g, '');
    var list = (links || []).filter(function (l) { return l && l.name; })
      .sort(function (a, b) { return b.name.length - a.name.length; });

    if (!list.length) {
      bubble.textContent = text;
      return;
    }

    var i = 0;
    while (i < text.length) {
      var hit = null, hitIdx = -1;
      for (var k = 0; k < list.length; k++) {
        var idx = text.indexOf(list[k].name, i);
        if (idx >= 0 && (hitIdx < 0 || idx < hitIdx)) { hitIdx = idx; hit = list[k]; }
      }
      if (hitIdx < 0) {
        bubble.appendChild(document.createTextNode(text.slice(i)));
        break;
      }
      if (hitIdx > i) {
        bubble.appendChild(document.createTextNode(text.slice(i, hitIdx)));
      }
      var a = document.createElement('a');
      a.className = 'ai-link';
      a.href = hit.url;
      a.textContent = hit.name;
      bubble.appendChild(a);
      i = hitIdx + hit.name.length;
    }

    var bar = document.createElement('div');
    bar.className = 'ai-links';
    list.forEach(function (l) {
      var chip = document.createElement('a');
      chip.className = 'ai-chip';
      chip.href = l.url;
      chip.textContent = l.name + ' ›';
      bar.appendChild(chip);
    });
    bubble.parentNode.insertBefore(bar, bubble.nextSibling);
  }

  /** 会话 id：优先 crypto.randomUUID，老浏览器退回时间戳+随机串 */
  function newAiConversationId() {
    if (window.crypto && typeof crypto.randomUUID === 'function') return crypto.randomUUID();
    return 'c' + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);
  }

  function sendAiMessage() {
    if (aiBusy) return;
    var input = document.getElementById('aiText');
    var text = (input.value || '').trim();
    if (!text) return;
    input.value = '';
    appendAiMsg('user', text);
    aiHistory.push({ role: 'user', content: text });
    if (!aiConversationId) aiConversationId = newAiConversationId();

    aiBusy = true;
    var bubble = appendAiMsg('bot', '正在思考…');
    bubble.classList.add('typing');

    api.post('/ai/chat', { messages: aiHistory.slice(-10), shopId: aiCurrentShopId(), conversationId: aiConversationId })
      .then(function (res) {
        res = res || {};
        var reply = res.reply || '（没有收到回复）';
        renderAiReply(bubble, reply, res.links || []);
        appendAiRoute(bubble, res.route, res.steps);
        aiHistory.push({ role: 'assistant', content: reply });
      })
      .catch(function (e) {
        bubble.classList.remove('typing');
        bubble.textContent = '出错了：' + e.message;
      })
      .then(function () {
        aiBusy = false;
        var box = document.getElementById('aiMsgs');
        box.scrollTop = box.scrollHeight;
      });
  }

  /* ---------------- 路由 ---------------- */
  function render() {
    var hash = location.hash.replace(/^#/, '') || '/home';
    var parts = hash.split('/').filter(Boolean);

    var section = parts[0] || 'home';
    if (section === 'me' && parts[1] === 'edit') section = 'me';
    if (section === 'user' || section === 'follows' || section === 'fans' || section === 'orders') section = 'me';

    document.querySelectorAll('.nav a').forEach(function (a) {
      a.classList.toggle('active', a.dataset.nav === section);
    });

    if (parts[0] === 'me' && parts[1] === 'edit') return renderEditProfile();
    if (parts[0] === 'user' && parts[1]) return renderUser(parts[1]);
    if (parts[0] === 'follows' && parts[1]) return renderFollowList(parts[1], 'follows');
    if (parts[0] === 'fans' && parts[1]) return renderFollowList(parts[1], 'fans');
    if (parts[0] === 'orders') return renderOrders();
    if (parts[0] === 'shop' && parts[1]) return renderShop(parts[1]);
    if (parts[0] === 'blog' && parts[1] === 'new' && parts[2]) return renderBlogNew(parts[2]);
    if (parts[0] === 'blog' && parts[1]) return renderBlogDetail(parts[1]);
    if (parts[0] === 'blog') return renderBlog();
    if (parts[0] === 'me') return renderMe();
    return renderHome();
  }

  window.addEventListener('hashchange', render);
  initAiWidget();
  bindLogin();
  render();
})();
