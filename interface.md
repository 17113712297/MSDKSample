#1.1航线信息：
GET /airlineInfo?siteId=11&deviceId=1&airlineKey=AAAA&detectTimeCur=20250701125959
| 属性名 | 类型 | 描述 |
| --- | --- | --- |
| siteId | int | 站点ID，需可设置，默认11 |
| deviceId | int | 设备ID，需可设置，默认1 |
| airlineKey | String | 航线唯一标识 |
| detectTimeCur | String | 检测时间，格式：20250701125959 |



## 1.8 文件上传

航点照片和航线视频共用 `POST /upload2WRJ`。请求体为 `multipart/form-data`，文件字段名为 `file`，该字段的 `filename` 与 URL 查询参数 `file` 一致。

### 航点照片

```http
POST /upload2WRJ?file=202612101343-1_3.jpg&detectTimeCur=20261210134359
```

照片使用 `image/jpeg`，文件名格式为 `{yyyyMMddHHmm}-{航点编号}_{照片序号}.jpg`。时间取 1.1 航线信息中 `detectTimeCur` 的前 12 位。航点编号使用从 1 开始的停留点编号。每个停留点抓拍三张，序号依次为 `1`、`2`、`3`。示例文件名表示第 1 个航点的第 3 张照片。

查询参数 `detectTimeCur` 传入完整的 14 位任务时间 `yyyyMMddHHmmss`。接收端用它确定批次目录，并保留照片的文件名。

### 航线视频

```http
POST /upload2WRJ?file=20261210134359-vcr-0001.mp4
```

视频使用 `video/mp4`，文件名格式为 `{detectTimeCur}-vcr-0001.mp4`。它对应一段航线录像，文件名前缀使用完整的 14 位任务时间。查询参数只传 `file`，接收端从文件名前缀取得批次时间。

同一任务的照片和视频归到同一个目录，上面两个示例的批次时间均为 `20261210134359`。旧格式文件仍按 14 位文件名前缀归档，例如 `20251021154142-pic-0001.jpg` 和 `20251021154142-file-0001.txt`。

### 返回值

响应正文为 `1` 表示上传成功，`2` 表示上传失败。

## 1.11 视频上传完成通知

```http
GET /sendPicOver?siteId=11&deviceId=1&airlineKey=AAAA&takeoffState=1&detectTimeCur=20261210134359
```

视频上传成功后发送此通知。

| 属性名 | 类型 | 描述 |
| --- | --- | --- |
| siteId | int | 站点ID，需可设置，默认11 |
| deviceId | int | 设备ID，需可设置，默认1 |
| airlineKey | String | 当前航线唯一标识 |
| takeoffState | int | 此通知传 `1` |
| detectTimeCur | String | 完整的 14 位任务时间，格式为 `yyyyMMddHHmmss` |

| 属性名 | 类型 | 描述 |
| --- | --- | --- |
| resultCode | Integer | `1` 成功，`2` 失败，`3` 数据格式不正确 |

成功响应示例

```json
{ "resultCode": 1 }
```



