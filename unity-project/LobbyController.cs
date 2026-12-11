// LobbyController.cs — 大厅最小可运行：加载 shader 常驻 + 拼装一个角色 + 环绕相机
//
// 依赖：UmaBundleLoader / UmaAssetResolver / UmaCharacterLoader
// 用法：把本脚本挂在任意 GameObject，或靠 Bootstrap 在进入大厅时 AddComponent。
using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using UnityEngine;

namespace UmaMeta
{
    public class LobbyController : MonoBehaviour
    {
        [Tooltip("角色 body prefab 名，例如 pfb_bdy1001_00")]
        public string BodyPrefab = "pfb_bdy1001_00";
        [Tooltip("角色 head prefab 名，例如 pfb_hds1001_00")]
        public string HeadPrefab = "pfb_hds1001_00";
        [Tooltip("相机环绕速度（度/秒）")]
        public float OrbitSpeed = 12f;

        GameObject _chara;
        Camera _cam;
        Light _key, _fill;
        readonly List<AssetBundle> _resident = new List<AssetBundle>();

        void Start()
        {
            SetupCamera();
            SetupLight();
            StartCoroutine(LoadAll());
        }

        void SetupCamera()
        {
            _cam = Camera.main;
            if (_cam == null)
            {
                var go = new GameObject("MainCamera");
                go.tag = "MainCamera";
                _cam = go.AddComponent<Camera>();
                go.AddComponent<AudioListener>();
            }
            _cam.clearFlags = CameraClearFlags.SolidColor;
            _cam.backgroundColor = new Color(0.07f, 0.08f, 0.11f);
            _cam.fieldOfView = 35f;
            _cam.transform.position = new Vector3(0f, 1.35f, 3.2f);
            _cam.transform.LookAt(new Vector3(0f, 1.05f, 0f));
        }

        void SetupLight()
        {
            var k = new GameObject("KeyLight");
            k.transform.SetParent(transform, false);
            k.transform.rotation = Quaternion.Euler(38f, -35f, 0f);
            _key = k.AddComponent<Light>();
            _key.type = LightType.Directional;
            _key.intensity = 1.15f;
            _key.color = new Color(1f, 0.97f, 0.92f);
            _key.shadows = LightShadows.Soft;

            var f = new GameObject("FillLight");
            f.transform.SetParent(transform, false);
            f.transform.rotation = Quaternion.Euler(-15f, 150f, 0f);
            _fill = f.AddComponent<Light>();
            _fill.type = LightType.Directional;
            _fill.intensity = 0.55f;
            _fill.color = new Color(0.75f, 0.82f, 1f);
            _fill.shadows = LightShadows.None;
        }

        IEnumerator LoadAll()
        {
            // 1) shader bundle 常驻（最先加载，否则材质全粉）
            yield return LoadResidentShaders();

            // 2) 角色
            yield return LoadCharacter();

            // 3) 把角色放到原点
            if (_chara != null)
            {
                _chara.transform.position = Vector3.zero;
                _chara.transform.rotation = Quaternion.Euler(0f, 180f, 0f);
            }
        }

        IEnumerator LoadResidentShaders()
        {
            // manifest 里 shader 分类是个单文件 bundle，名字通常就叫 "shader"
            var candidates = new[] { "shader", "assets/_gallop/resources/shader" };
            foreach (var path in candidates)
            {
                var local = UmaAssetResolver.BundleLocalPathOf(path);
                if (string.IsNullOrEmpty(local)) continue;
                var ab = UmaBundleLoader.LoadCached(local);
                if (ab != null)
                {
                    _resident.Add(ab);
                    var all = ab.LoadAllAssets();
                    Debug.Log($"[Lobby] shader bundle 已加载：{path}，{all.Length} 个资源");
                    yield break;
                }
            }
            Debug.LogWarning("[Lobby] 没找到 shader bundle，材质可能显示为粉色");
        }

        IEnumerator LoadCharacter()
        {
            if (string.IsNullOrEmpty(BodyPrefab))
            {
                Debug.LogError("[Lobby] BodyPrefab 为空");
                yield break;
            }

            GameObject body = null;
            Exception err = null;
            try
            {
                body = UmaCharacterLoader.LoadCharacter(BodyPrefab, HeadPrefab, null);
            }
            catch (Exception e) { err = e; }

            if (err != null)
            {
                Debug.LogError("[Lobby] 角色加载异常：" + err.Message);
                yield break;
            }
            if (body == null)
            {
                Debug.LogError("[Lobby] 角色加载失败（检查 index.json 与 bundle 是否齐全）");
                yield break;
            }
            _chara = body;
            var anims = body.GetComponentsInChildren<Animator>(true);
            Debug.Log($"[Lobby] 角色就绪：{body.name}，{body.GetComponentsInChildren<Renderer>(true).Length} 个 Renderer，{anims.Length} 个 Animator");

            // 没有动画就先摆成待机姿势：轻微呼吸
            StartCoroutine(Breathe(body.transform));
        }

        IEnumerator Breathe(Transform root)
        {
            var baseScale = root.localScale;
            while (true)
            {
                float s = 1f + Mathf.Sin(Time.time * 1.6f) * 0.004f;
                root.localScale = new Vector3(baseScale.x, baseScale.y * s, baseScale.z);
                yield return null;
            }
        }

        void Update()
        {
            if (_cam != null)
            {
                var target = new Vector3(0f, 1.05f, 0f);
                var dir = _cam.transform.position - target;
                _cam.transform.position = target + Quaternion.Euler(0f, OrbitSpeed * Time.deltaTime, 0f) * dir;
                _cam.transform.LookAt(target);
            }
        }

        void OnDestroy()
        {
            foreach (var ab in _resident) if (ab != null) ab.Unload(false);
        }
    }
}
