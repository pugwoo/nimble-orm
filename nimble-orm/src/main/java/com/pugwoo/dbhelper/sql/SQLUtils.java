package com.pugwoo.dbhelper.sql;

import com.pugwoo.dbhelper.annotation.*;
import com.pugwoo.dbhelper.enums.DatabaseTypeEnum;
import com.pugwoo.dbhelper.enums.FeatureEnum;
import com.pugwoo.dbhelper.enums.JoinTypeEnum;
import com.pugwoo.dbhelper.exception.*;
import com.pugwoo.dbhelper.impl.DBHelperContext;
import com.pugwoo.dbhelper.json.NimbleOrmJSON;
import com.pugwoo.dbhelper.utils.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SQL解析工具类
 * 
 * @author pugwoo
 * 2017年3月16日 23:02:47
 */
public class SQLUtils {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(SQLUtils.class);

	/**
	 * select 字段 from t_table, 不包含where子句及以后的语句
	 * @param clazz 注解了Table的类
	 * @param isSelect1 是否只select 1，不查询实际字段
	 * @param features 将dbHelper的特性开关传入，用于处理生成的SQL
	 * @param postSql 将postSql传入，目前仅用于确定select 1字段的附加computed字段是否加入
	 * @return 返回拼凑返回的SQL
	 */
	public static String getSelectSQL(DatabaseTypeEnum databaseType, Class<?> clazz,
									  boolean isSelect1,
									  Map<FeatureEnum, Boolean> features, String postSql) {
		StringBuilder sql = new StringBuilder();
		sql.append("SELECT ");

		// 处理join方式clazz
		JoinTable joinTable = DOInfoReader.getJoinTable(clazz);
		if(joinTable != null) {
			Field leftTableField = DOInfoReader.getJoinLeftTable(clazz);
			Field rightTableField = DOInfoReader.getJoinRightTable(clazz);
			
			JoinLeftTable joinLeftTable = leftTableField.getAnnotation(JoinLeftTable.class);
			JoinRightTable joinRightTable = rightTableField.getAnnotation(JoinRightTable.class);

			if(isSelect1) {
			    sql.append("1");
				String computedColumnsForCountSelect = getComputedColumnsForCountSelect(databaseType,
						leftTableField.getType(), joinLeftTable.alias() + ".", features, postSql);
				if (InnerCommonUtils.isNotBlank(computedColumnsForCountSelect)) {
					sql.append(",").append(computedColumnsForCountSelect);
				}
				computedColumnsForCountSelect = getComputedColumnsForCountSelect(databaseType,
						rightTableField.getType(), joinRightTable.alias() + ".", features, postSql);
				if (InnerCommonUtils.isNotBlank(computedColumnsForCountSelect)) {
					sql.append(",").append(computedColumnsForCountSelect);
				}
            } else {
                List<Field> fields1 = DOInfoReader.getColumns(leftTableField.getType());
                List<Field> fields2 = DOInfoReader.getColumns(rightTableField.getType());
                sql.append(joinColumnForSelect(databaseType, fields1,  joinLeftTable.alias() + ".", features));
                sql.append(",");
                sql.append(joinColumnForSelect(databaseType, fields2,  joinRightTable.alias() + ".", features));
            }

	        sql.append(" FROM ").append(getTableName(databaseType, leftTableField.getType()))
	           .append(" ").append(joinLeftTable.alias()).append(" ");
			if (databaseType == DatabaseTypeEnum.MYSQL && InnerCommonUtils.isNotBlank(joinLeftTable.forceIndex())) {
				sql.append(" FORCE INDEX(").append(joinLeftTable.forceIndex()).append(") ");
			}

			String join = InnerCommonUtils.isBlank(joinTable.joinTypeAsString()) ?
					joinTable.joinType().getCode() : joinTable.joinTypeAsString();
	        sql.append(join).append(" ");

	        sql.append(getTableName(databaseType, rightTableField.getType())).append(" ").append(joinRightTable.alias());
			if (databaseType == DatabaseTypeEnum.MYSQL && InnerCommonUtils.isNotBlank(joinRightTable.forceIndex())) {
				sql.append(" FORCE INDEX(").append(joinRightTable.forceIndex()).append(") ");
			}
	        if(InnerCommonUtils.isBlank(joinTable.on())) {
	        	throw new OnConditionIsNeedException("join table :" + clazz.getName());
	        }
	        sql.append(" on ").append(joinTable.on());
	        
		} else {
			Table table = DOInfoReader.getTable(clazz);
			if (InnerCommonUtils.isNotBlank(table.virtualTableSQL())) {
				if (InnerCommonUtils.isNotBlank(table.value())) {
					LOGGER.warn("table DO class:{} table name:{} is ignored because virtualTableSQL has value:{}",
							clazz, table.value(), table.virtualTableSQL());
				}
				return table.virtualTableSQL();
			}
			if (InnerCommonUtils.isNotBlank(table.virtualTablePath())) {
				if (InnerCommonUtils.isNotBlank(table.value())) {
					LOGGER.warn("table DO class:{} table name:{} is ignored because virtualTablePath has value:{}",
							clazz, table.value(), table.virtualTableSQL());
				}
				return InnerCommonUtils.readClasspathResourceAsString(table.virtualTablePath());
			}

			if(isSelect1) {
			    sql.append("1");
				String computedColumnsForCountSelect = getComputedColumnsForCountSelect(databaseType,
						clazz, null, features, postSql);
				if (InnerCommonUtils.isNotBlank(computedColumnsForCountSelect)) {
					sql.append(",").append(computedColumnsForCountSelect);
				}
			} else {
                List<Field> fields = DOInfoReader.getColumns(clazz);
                sql.append(joinColumnForSelect(databaseType, fields, null, features));
            }

			sql.append(" FROM ").append(getTableName(databaseType, clazz)).append(" ").append(table.alias());
		}
		
		return sql.toString();
	}

	/**
	 * 获得计算列同时也是postSql中出现的列的Column的集合
	 */
	private static String getComputedColumnsForCountSelect(DatabaseTypeEnum databaseType, Class<?> clazz, String fieldPrefix,
													Map<FeatureEnum, Boolean> features, String postSql) {
		List<Field> fields = DOInfoReader.getColumns(clazz);

		List<Field> field2 = new ArrayList<>();
		for (Field field : fields) {
			Column column = field.getAnnotation(Column.class);
			if (column != null && InnerCommonUtils.isNotBlank(column.computed())) {
				// 这里用简单的postSql是否出现计算列的字符串来判断计算列是否要加入，属于放宽松的做法，程序不会有bug，但优化有空间
				if (postSql != null && postSql.contains(column.value())) {
					field2.add(field);
				}
			}
		}

		if (field2.isEmpty()) {
			return "";
		} else {
			return joinColumnForSelect(databaseType, field2,  fieldPrefix, features);
		}
	}
	
	/**
	 * select count(1) from t_table, 不包含where子句及以后的语句
	 * @param clazz 注解了Table的表
	 * @return 生成的SQL
	 */
	public static String getSelectCountSQL(DatabaseTypeEnum databaseType, Class<?> clazz) {
		StringBuilder sql = new StringBuilder();
		sql.append("SELECT count(*)");
		
		// 处理join方式clazz
		JoinTable joinTable = DOInfoReader.getJoinTable(clazz);
		if(joinTable != null) {
			Field leftTableField = DOInfoReader.getJoinLeftTable(clazz);
			Field rightTableField = DOInfoReader.getJoinRightTable(clazz);
			
			JoinLeftTable joinLeftTable = leftTableField.getAnnotation(JoinLeftTable.class);
			JoinRightTable joinRightTable = rightTableField.getAnnotation(JoinRightTable.class);

	        sql.append(" FROM ").append(getTableName(databaseType, leftTableField.getType()))
	           .append(" ").append(joinLeftTable.alias()).append(" ");
			if (databaseType == DatabaseTypeEnum.MYSQL && InnerCommonUtils.isNotBlank(joinLeftTable.forceIndex())) {
				sql.append(" FORCE INDEX(").append(joinLeftTable.forceIndex()).append(") ");
			}

			String join = InnerCommonUtils.isBlank(joinTable.joinTypeAsString()) ?
					joinTable.joinType().getCode() : joinTable.joinTypeAsString();
	        sql.append(join).append(" ");

	        sql.append(getTableName(databaseType, rightTableField.getType())).append(" ").append(joinRightTable.alias());
			if (databaseType == DatabaseTypeEnum.MYSQL && InnerCommonUtils.isNotBlank(joinRightTable.forceIndex())) {
				sql.append(" FORCE INDEX(").append(joinRightTable.forceIndex()).append(") ");
			}
	        if(InnerCommonUtils.isBlank(joinTable.on())) {
	        	throw new OnConditionIsNeedException("join table VO:" + clazz.getName());
	        }
	        sql.append(" on ").append(joinTable.on());
	        
		} else {
			Table table = DOInfoReader.getTable(clazz);
			if (InnerCommonUtils.isNotBlank(table.virtualTableSQL())) {
				if (InnerCommonUtils.isNotBlank(table.value())) {
					LOGGER.warn("table DO class:{} table name:{} is ignored because virtualTable has value:{}",
							clazz, table.value(), table.virtualTableSQL());
				}
				sql.append(" FROM ( ").append(table.virtualTableSQL()).append(" )");
				return sql.toString();
			}
			if (InnerCommonUtils.isNotBlank(table.virtualTablePath())) {
				if (InnerCommonUtils.isNotBlank(table.value())) {
					LOGGER.warn("table DO class:{} table name:{} is ignored because virtualTablePath has value:{}",
							clazz, table.value(), table.virtualTablePath());
				}
				String vSQL = InnerCommonUtils.readClasspathResourceAsString(table.virtualTablePath());
				sql.append(" FROM ( ").append(vSQL).append(" )");
				return sql.toString();
			}

			sql.append(" FROM ").append(getTableName(databaseType, clazz)).append(" ").append(table.alias());
		}
		
		return sql.toString();
	}
	
	/**
	 * 获得主键where子句，包含where关键字。会自动处理软删除条件
	 * 
	 * @param t 注解了Table的类的对象
	 * @param keyValues 返回传入sql的参数，如果提供list则写入
	 * @return 返回值前面会带空格，以确保安全。
	 * @throws NoKeyColumnAnnotationException 当t的类没有注解任何isKey=true的列时抛出
	 * @throws NullKeyValueException 当t中的主键都是null时抛出
	 */
	public static <T> String getKeysWhereSQL(DatabaseTypeEnum databaseType, T t, List<Object> keyValues)
	    throws NoKeyColumnAnnotationException, NullKeyValueException {
		
		List<Field> keyFields = DOInfoReader.getKeyColumns(t.getClass());
		
		List<Object> _keyValues = new ArrayList<>();
		String where = joinWhereAndGetValue(databaseType, keyFields, "AND", _keyValues, t);
		
		// 检查主键不允许为null
		for(Object value : _keyValues) {
			if(value == null) {
				throw new NullKeyValueException();
			}
		}
		
		if(keyValues != null) {
			keyValues.addAll(_keyValues);
		}
		
		return autoSetSoftDeleted(databaseType, "WHERE " + where, t.getClass());
	}
	
	/**
	 * 获得主键where子句，包含where关键字
	 * 
	 * @param clazz 注解了Table的类
	 * @throws NoKeyColumnAnnotationException 当没有注解isKey=1的列时抛出
	 */
	public static String getKeysWhereSQLWithoutSoftDelete(DatabaseTypeEnum databaseType, Class<?> clazz)
			throws NoKeyColumnAnnotationException {
		List<Field> keyFields = DOInfoReader.getKeyColumns(clazz);
		String where = joinWhere(databaseType, keyFields, "AND");
		return "WHERE " + where;
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * @param t 注解了Table的对象
	 * @param values 必须，要插入的参数值
	 * @param isWithNullValue 标记是否将null字段放到insert语句中
	 * @return 生成的SQL
	 */
	public static <T> String getInsertSQL(DatabaseTypeEnum databaseType, T t, List<Object> values, boolean isWithNullValue) {
        StringBuilder sql = new StringBuilder("INSERT INTO ");

        List<Field> fields = DOInfoReader.getColumns(t.getClass());

        sql.append(getTableName(databaseType, t.getClass())).append(" (");
        List<Object> _values = new ArrayList<>(); // 之所以增加一个临时变量，是避免values初始不是空的易错情况
		String insertSql = joinAndGetValueForInsert(databaseType, fields, ",", _values, t, isWithNullValue);

		sql.append(insertSql);
        sql.append(") VALUES ");
        String dotSql = "(" + join("?", _values.size(), ",") + ")";
        sql.append(dotSql);
        values.addAll(_values);

		return sql.toString();
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * @param list 要插入的数据，非空
	 * @param values 返回的参数列表
	 * @return 插入的SQL
	 */
	public static <T> InsertSQLForBatchDTO getInsertSQLForBatch(DatabaseTypeEnum databaseType,
																Collection<T> list, List<Object> values) {
		StringBuilder sql = new StringBuilder("INSERT INTO ");

		// 获得元素的class，list非空，因此clazz和t肯定有值
		Class<?> clazz = list.iterator().next().getClass();
		List<Field> fields = DOInfoReader.getColumns(clazz);

		// 根据list的值，只留下有值的field和非computed的列
		fields = filterFieldWithValue(fields, list);

		appendTableName(databaseType, sql, clazz);
		appendInsertColumnSql(databaseType, sql, fields);

		int sqlLogEndIndex = 0;
		int paramLogEndIndex = 0;
		boolean isFirst = true;
		for (T t : list) {
			sql.append(isFirst ? "VALUES" : ",");
			appendValueForBatchInsert(sql, fields, values, t, databaseType);
			if (isFirst) {
				sqlLogEndIndex = sql.length();
				paramLogEndIndex = values.size();
			}
			isFirst = false;
		}

		return new InsertSQLForBatchDTO(sql.toString(), sqlLogEndIndex, paramLogEndIndex);
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * @param list 要插入的数据，非空
	 * @param values 返回的参数列表
	 * @return 插入的SQL
	 */
	public static InsertSQLForBatchDTO getInsertSQLForBatch(DatabaseTypeEnum databaseType,
			String tableName, Collection<Map<String, Object>> list,
			List<Object> values) {
		StringBuilder sql = new StringBuilder("INSERT INTO ");
		sql.append(getTableName(databaseType, tableName.trim()));
		sql.append(" (");

		boolean isFirst = true;
		int sqlLogEndIndex = 0;
		int paramLogEndIndex = 0;

		// 先从map获得所有的列
		Set<String> colSet = new HashSet<>();
		for (Map<String, Object> map : list) {
			colSet.addAll(map.keySet());
		}
		List<String> cols = new ArrayList<>(colSet);

		for (Map<String, Object> map : list) {
			StringBuilder sb = new StringBuilder("(");
			for (String col : cols) {
				Object value = map.get(col);
				if (value == null) {
					sb.append(SQLDialect.getInsertDefaultValue(databaseType));
				} else {
					sb.append("?");
					values.add(value);
				}
				sb.append(",");
			}
			if (isFirst) {
				for (int i = 0; i < cols.size(); i++) {
					if (i != 0) {
						sql.append(",");
					}
					sql.append(getColumnName(databaseType, cols.get(i)));
				}
				sql.append(") VALUES ");
			} else {
				sql.append(",");
			}
			String dotSql = sb.substring(0, sb.length() - 1) + ")";
			sql.append(dotSql);

			if (isFirst) {
				sqlLogEndIndex = sql.length();
				paramLogEndIndex = values.size();
				isFirst = false;
			}
		}

		return new InsertSQLForBatchDTO(sql.toString(), sqlLogEndIndex, paramLogEndIndex);
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * @param values 返回的参数列表
	 * @return 插入的SQL
	 */
	public static InsertSQLForBatchDTO getInsertSQLForBatch(DatabaseTypeEnum databaseType,
															String tableName, List<String> cols,
															Collection<Object[]> list,
															List<Object> values) {
		StringBuilder sql = new StringBuilder("INSERT INTO ");
		sql.append(getTableName(databaseType, tableName.trim()));
		sql.append(" (");

		boolean isFirst = true;
		int sqlLogEndIndex = 0;
		int paramLogEndIndex = 0;

		for (Object[] valueArray : list) {
			StringBuilder sb = new StringBuilder("(");
			for (Object value : valueArray) {
				if (value == null) {
					sb.append(SQLDialect.getInsertDefaultValue(databaseType));
				} else {
					sb.append("?");
					values.add(value);
				}
				sb.append(",");
			}
			if (isFirst) {
				for (int i = 0; i < cols.size(); i++) {
					if (i != 0) {
						sql.append(",");
					}
					sql.append(getColumnName(databaseType, cols.get(i)));
				}
				sql.append(") VALUES ");
			} else {
				sql.append(",");
			}
			String dotSql = sb.substring(0, sb.length() - 1) + ")";
			sql.append(dotSql);

			if (isFirst) {
				sqlLogEndIndex = sql.length();
				paramLogEndIndex = values.size();
				isFirst = false;
			}
		}

		return new InsertSQLForBatchDTO(sql.toString(), sqlLogEndIndex, paramLogEndIndex);
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * 说明：这种方式是交给jdbc驱动来处理批量插入。
	 *
	 * @param list 要插入的数据，非空
	 * @param values 返回的参数列表
	 * @return 插入的SQL
	 */
	public static <T> String getInsertSQLForBatchForJDBCTemplate(DatabaseTypeEnum databaseType,
																 Collection<T> list, List<Object[]> values) {
		StringBuilder sql = new StringBuilder("INSERT INTO ");

		// 获得元素的class，list非空，因此clazz和t肯定有值
		Class<?> clazz = list.iterator().next().getClass();
		List<Field> fields = DOInfoReader.getColumns(clazz);

		// 根据list的值，只留下有值的field和非computed的列
		fields = filterFieldWithValue(fields, list);

		appendTableName(databaseType, sql, clazz);
		sql.append(" (");

		boolean isFirst = true;
		for (T t : list) {
			List<Object> _values = new ArrayList<>();
			String insertSql = joinAndGetValueForInsert(databaseType, fields, ",", _values, t, true);
			if (isFirst) {
				sql.append(insertSql);
				sql.append(") VALUES ");
				String dotSql = "(" + join("?", _values.size(), ",") + ")";
				sql.append(dotSql);
			}
			isFirst = false;
			values.add(_values.toArray());
		}

		return sql.toString();
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * 说明：这种方式是交给jdbc驱动来处理批量插入。
	 *
	 * @param tableName 要插入的表名
	 * @param list 列和数据的集合
	 * @param values 返回的参数列表
	 * @return 插入的SQL
	 */
	public static String getInsertSQLForBatchForJDBCTemplate(DatabaseTypeEnum databaseType, String tableName,
			Collection<Map<String, Object>> list, List<Object[]> values) {
		StringBuilder sql = new StringBuilder("INSERT INTO ");
		sql.append(getTableName(databaseType, tableName.trim()));
		sql.append(" (");

		// 先从map获得所有的列
		Set<String> colSet = new HashSet<>();
		for (Map<String, Object> map : list) {
			colSet.addAll(map.keySet());
		}

		List<String> cols = new ArrayList<>(colSet);
		boolean isFirst = true;
		for (Map<String, Object> map : list) {
			List<Object> _values = new ArrayList<>();
			for (String col : cols) {
				_values.add(map.get(col));
			}
			if (isFirst) {
				boolean isColFirst = true;
				for (String col : cols) {
					if (!isColFirst) {
						sql.append(",");
					} else {
						isColFirst = false;
					}
					sql.append(getColumnName(databaseType, col.trim()));
				}

				sql.append(") VALUES ");
				String dotSql = "(" + join("?", _values.size(), ",") + ")";
				sql.append(dotSql);
				isFirst = false;
			}
			values.add(_values.toArray());
		}

		return sql.toString();
	}

	/**
	 * 生成insert语句insert into (...) values (?,?,?)，将值放到values中。
	 * 说明：这种方式是交给jdbc驱动来处理批量插入。
	 *
	 * @param tableName 要插入的表名
	 * @param cols 列和列表
	 * @return 插入的SQL
	 */
	public static String getInsertSQLForBatchForJDBCTemplate(DatabaseTypeEnum databaseType,
															 String tableName, List<String> cols) {
		StringBuilder sql = new StringBuilder();
		sql.append("INSERT INTO ").append(getTableName(databaseType, tableName.trim())).append(" (");
		boolean isFirst = true;
		for(String col : cols) {
			if (!isFirst) {
				sql.append(",");
			} else {
				isFirst = false;
			}
			sql.append(getColumnName(databaseType, col.trim()));
		}
		sql.append(") VALUES (").append(join("?", cols.size(), ",")).append(")");
		return sql.toString();
	}

	private static <T> List<Field> filterFieldWithValue(List<Field> fields, Collection<T> list) {
		fields = InnerCommonUtils.filter(fields, o -> {
			Column column = o.getAnnotation(Column.class);
			return column != null && InnerCommonUtils.isBlank(column.computed());
		});

		List<Field> result = new ArrayList<>();
		for (Field field : fields) {
			for (T t : list) {
				if (DOInfoReader.getValue(field, t) != null) {
					result.add(field);
					break;
				}
			}
		}
		return result;
	}

	private static void appendValueForBatchInsert(StringBuilder sb, List<Field> fields, List<Object> values,
												  Object obj, DatabaseTypeEnum databaseType) {
		if(values == null || obj == null) {
			throw new InvalidParameterException("joinAndGetValueForInsert require values and obj");
		}

		sb.append("(");
		for(int i = 0; i < fields.size(); i++) {
			if (i > 0) {
				sb.append(",");
			}
			Field field = fields.get(i);
			Column column = field.getAnnotation(Column.class);
			if(InnerCommonUtils.isNotBlank(column.computed())) {
				continue; // insert不加入computed字段
			}

			Object value = DOInfoReader.getValue(field, obj);
			if(value != null) {
				if (column.isJSON()) {
					value = NimbleOrmJSON.toJson(value);
				}
				if (databaseType == DatabaseTypeEnum.CLICKHOUSE && field.getType().equals(byte[].class)
				    && value instanceof byte[]) {
					value = InnerCommonUtils.encodeBase64((byte[])value);
				}
			}

			if (value == null) {
				sb.append(SQLDialect.getInsertDefaultValue(databaseType));
			} else {
				sb.append("?");
				values.add(value);
			}
		}
		sb.append(")");
	}

	public static class BatchUpdateResultDTO {
		private String sql;
		private String logSql;
		private List<Object> logParams;

		public String getSql() {
			return sql;
		}

		public void setSql(String sql) {
			this.sql = sql;
		}

		public String getLogSql() {
			return logSql;
		}

		public void setLogSql(String logSql) {
			this.logSql = logSql;
		}

		public List<Object> getLogParams() {
			return logParams;
		}

		public void setLogParams(List<Object> logParams) {
			this.logParams = logParams;
		}
	}

	/**
	 * 生成批量update的sql
	 * @param list 要更新的对象
	 * @param values sql中对应的参数
	 * @param casVersionColumn cas版本号列，如果为null则表示没有
	 * @param keyColumn 主键列，目前的主键列只有一列，在外层调用时限制了
	 * @param notKeyColumns 非主键列
	 * @return 批量update的sql；如果返回空字符串表示不需要更新，且应该当成功处理
	 */
	public static <T> BatchUpdateResultDTO getBatchUpdateSQL(DatabaseTypeEnum databaseType,
			Collection<T> list, List<Object> values, Field casVersionColumn,
			Field keyColumn, List<Field> notKeyColumns, Class<?> clazz) {

		// 1. 找出所有的主键的值，如果值为null，这抛出异常
		List<Object> keys = new ArrayList<>(list.size());
		for (T t : list) {
			Object key = DOInfoReader.getValue(keyColumn, t);
			if (key == null) {
				throw new NullKeyValueException("class:" + t.getClass().getName() + ",values:" + NimbleOrmJSON.toJsonNoException(t));
			}
			keys.add(key);
		}

		// 2. 找出所有非null的字段，对于list中已经全是null的字段，不参与update
		List<Field> notKeyNotNullFields = new ArrayList<>();
		for (Field field : notKeyColumns) {
			for (T t : list) {
				if (DOInfoReader.getValue(field, t) != null) {
					notKeyNotNullFields.add(field);
					break;
				}
			}
		}
		if (casVersionColumn == null && notKeyNotNullFields.isEmpty()) {
			BatchUpdateResultDTO dto = new BatchUpdateResultDTO();
			dto.setSql("");
			return dto; // 没有需要更新的列
		}

		StringBuilder sql = new StringBuilder();
		StringBuilder logSql = new StringBuilder();
		List<Object> logParams = new ArrayList<>();

		// 3. 生成update语句
		sql.append("UPDATE ").append(getTableName(databaseType, clazz)).append(" SET ");
		logSql.append(sql);

		boolean isFirst = true;
		for (Field field : notKeyNotNullFields) {
			if (isFirst) {
				isFirst = false;
			} else {
				sql.append(",");
				logSql.append(",");
			}

			sql.append(getColumnName(databaseType, field)).append("=(CASE");
			logSql.append(getColumnName(databaseType, field)).append("=(CASE");

			boolean isFirstT = true;
			for (T t : list) {
				StringBuilder sqlOld = null;
				List<Object> valuesOld = null;
				if (isFirstT) {
					sqlOld = sql;
					valuesOld = values;
					sql = new StringBuilder();
					values = new ArrayList<>();
				}

				if (casVersionColumn == null) { // 没有CAS的场景
					sql.append(" WHEN ").append(getColumnName(databaseType, keyColumn)).append("=? THEN ");
					values.add(DOInfoReader.getValue(keyColumn, t));

					Object value = DOInfoReader.getValue(field, t);
					if (value == null) {
						sql.append(getColumnName(databaseType, field));
					} else {
						if (field.getAnnotation(Column.class).isJSON()) {
							value = NimbleOrmJSON.toJson(value);
						}
						if (databaseType == DatabaseTypeEnum.CLICKHOUSE && field.getType().equals(byte[].class)
						   && value instanceof byte[]) {
							value = InnerCommonUtils.encodeBase64((byte[])value);
						}

						sql.append("?");
						values.add(value);
					}
				} else {
					sql.append(" WHEN ").append(getColumnName(databaseType, keyColumn)).append("=? AND ")
							.append(getColumnName(databaseType, casVersionColumn)).append("=? THEN ");
					values.add(DOInfoReader.getValue(keyColumn, t));
					values.add(DOInfoReader.getValue(casVersionColumn, t));

					Object value = DOInfoReader.getValue(field, t);
					if (value == null) {
						sql.append(getColumnName(databaseType, field));
					} else {
						if (field.getAnnotation(Column.class).isJSON()) {
							value = NimbleOrmJSON.toJson(value);
						}
						if (databaseType == DatabaseTypeEnum.CLICKHOUSE && field.getType().equals(byte[].class)
								&& value instanceof byte[]) {
							value = InnerCommonUtils.encodeBase64((byte[])value);
						}

						sql.append("?");
						values.add(value);
					}

					sql.append(" WHEN ").append(getColumnName(databaseType, keyColumn)).append("=? AND ")
							.append(getColumnName(databaseType, casVersionColumn)).append("!=? THEN ");
					values.add(DOInfoReader.getValue(keyColumn, t));
					values.add(DOInfoReader.getValue(casVersionColumn, t));
					sql.append(getColumnName(databaseType, field));
				}

				if (isFirstT) {
					logSql.append(sql);
					sqlOld.append(sql);
					valuesOld.addAll(values);
					logParams.addAll(values);
					sql = sqlOld;
					values = valuesOld;
					isFirstT = false;
				}
			}

			sql.append(" END)");
			logSql.append(" END)");
		}

		// 最后再追加CAS列的更新
		if (casVersionColumn != null) {
			if (!isFirst) {
				sql.append(",");
				logSql.append(",");
			}
			sql.append(getColumnName(databaseType, casVersionColumn)).append("=(CASE");
			logSql.append(getColumnName(databaseType, casVersionColumn)).append("=(CASE");

			boolean isFirstT = true;
			for (T t : list) {
				StringBuilder sqlOld = null;
				List<Object> valuesOld = null;
				if (isFirstT) {
					sqlOld = sql;
					valuesOld = values;
					sql = new StringBuilder();
					values = new ArrayList<>();
				}

				sql.append(" WHEN ").append(getColumnName(databaseType, keyColumn)).append("=? AND ")
						.append(getColumnName(databaseType, casVersionColumn)).append("=? THEN ")
						.append(getColumnName(databaseType, casVersionColumn)).append("+1");
				values.add(DOInfoReader.getValue(keyColumn, t));
				values.add(DOInfoReader.getValue(casVersionColumn, t));
				sql.append(" WHEN ").append(getColumnName(databaseType, keyColumn)).append("=? AND ")
						.append(getColumnName(databaseType, casVersionColumn)).append("!=? THEN ")
						.append(getColumnName(databaseType, casVersionColumn));
				values.add(DOInfoReader.getValue(keyColumn, t));
				values.add(DOInfoReader.getValue(casVersionColumn, t));

				if (isFirstT) {
					logSql.append(sql);
					sqlOld.append(sql);
					valuesOld.addAll(values);
					logParams.addAll(values);
					sql = sqlOld;
					values = valuesOld;
					isFirstT = false;
				}
			}

			sql.append(" END)");
			logSql.append(" END)");
		}

		String where = "WHERE " + getColumnName(databaseType, keyColumn) + " IN (?)";
		values.add(keys);
		if (!keys.isEmpty()) {
			logParams.add(keys.get(0)); // logParams只记录第一个key，也即第一行
		}

		// 对于casVersion，要将cas版本加入到where子句中，因为返回的affected rows应该是where match到的行数，而不是实际修改的行数
		if (casVersionColumn != null) {
			where += " AND (" + getColumnName(databaseType, keyColumn) + "," + getColumnName(databaseType, casVersionColumn) + ") IN (?)";
			List<Object[]> idAndCas = new ArrayList<>();
			List<Object[]> idAndCasForLogParams = new ArrayList<>();
			for (T t : list) {
				Object key = DOInfoReader.getValue(keyColumn, t);
				Object cas = DOInfoReader.getValue(casVersionColumn, t);
				idAndCas.add(new Object[]{key, cas});
				if (idAndCasForLogParams.isEmpty()) {
					idAndCasForLogParams.add(new Object[]{key, cas});
				}
			}
			values.add(idAndCas);
			logParams.add(idAndCasForLogParams);
		}

		where = autoSetSoftDeleted(databaseType, where, clazz);
		sql.append(where);
		logSql.append(where);

		BatchUpdateResultDTO dto = new BatchUpdateResultDTO();
		dto.setSql(sql.toString());
		dto.setLogSql(logSql.toString());
		dto.setLogParams(logParams);

		return dto;
	}

	/**
	 * 生成update语句
	 * @param t 注解了Table的对象
	 * @param values 要更新的值
	 * @param withNull 是否更新null值
	 * @param postSql 附带的where子句
	 * @return 返回值为null表示不需要更新操作，这个是这个方法特别之处
	 */
	public static <T> String getUpdateSQL(DatabaseTypeEnum databaseType,
										  T t, List<Object> values, boolean withNull, String postSql) {
		
		StringBuilder sql = new StringBuilder();
		sql.append("UPDATE ");
		
		List<Field> keyFields = DOInfoReader.getKeyColumns(t.getClass());
		List<Field> notKeyFields = DOInfoReader.getNotKeyColumns(t.getClass());
		
		sql.append(getTableName(databaseType, t.getClass())).append(" SET ");
		
		List<Object> setValues = new ArrayList<>();
		String setSql = joinSetAndGetValue(databaseType, notKeyFields, setValues, t, withNull);
		if(setValues.isEmpty()) {
			return null; // all field is empty, not need to update
		}
		sql.append(setSql);
		values.addAll(setValues);
		
		List<Object> whereValues = new ArrayList<>();
		String keyCondition = joinWhereAndGetValue(databaseType, keyFields, "AND", whereValues, t);
		// 检查key值是否有null的，不允许有null
		for(Object v : whereValues) {
			if(v == null) {
				throw new NullKeyValueException("The key of the update object must not be null.");
			}
		}
		values.addAll(whereValues);

		Field casVersionField = DOInfoReader.getCasVersionColumn(t.getClass());
		if(casVersionField != null) {
			List<Field> casVersionFields = new ArrayList<>();
			casVersionFields.add(casVersionField);
			List<Object> casValues = new ArrayList<>();
			String casWhere = joinWhereAndGetValue(databaseType, casVersionFields, "AND", casValues, t);
			if(casValues.size() != 1 || casValues.get(0) == null) {
				throw new CasVersionNotMatchException("casVersion column value is null");
			}
			values.add(casValues.get(0));
			keyCondition = keyCondition + " AND " + casWhere;
		}

		String where = "WHERE " + keyCondition;
		// 带上postSql
		if(postSql != null) {
			postSql = postSql.trim();
			if(!postSql.isEmpty()) {
				if(WHERE_PREFIX_PATTERN.matcher(postSql).find()) {
					where = prependWhereAndExpression(postSql, keyCondition);
				} else {
					where = where + " " + postSql;
				}
			}
		}
		
		sql.append(autoSetSoftDeleted(databaseType, where, t.getClass()));
		
		return sql.toString();
	}

	private static final Pattern WHERE_PREFIX_PATTERN = Pattern.compile("^where\\b", Pattern.CASE_INSENSITIVE);

	/**
	 * 将condExpression以AND关系插入到whereSql的where条件的【最前面】，whereSql原有的条件会作为一个整体，以保证OR的优先级正确。
	 * 例如：whereSql为 where a=? or b=? limit 1，condExpression为 id=?
	 *      那么返回：WHERE (id=? AND (a=? OR b=?)) LIMIT 1
	 * 由于condExpression放在最前面，所以condExpression的参数要放在whereSql的参数之前。
	 *
	 * @param whereSql 以where开头的sql子句
	 * @param condExpression 例如id=?，不带where或and关键字
	 */
	private static String prependWhereAndExpression(String whereSql, String condExpression) {
		String magic = "A" + UUID.randomUUID().toString().replace("-", "");
		String selectSql = "select * from dual ";
		try {
			PlainSelect plainSelect = (PlainSelect) CCJSqlParserUtil.parse(selectSql + whereSql);
			Expression ce = CCJSqlParserUtil.parseCondExpression(magic);
			plainSelect.setWhere(new FixedAndExpression(ce, plainSelect.getWhere()));
			String result = plainSelect.toString().substring(selectSql.length());
			return result.replace(magic, condExpression);
		} catch (Exception e) {
			LOGGER.error("fail to parse update postSql:{}, fallback to append it directly, "
					+ "please make sure the OR condition in postSql is wrapped with ()", whereSql, e);
			return "WHERE " + condExpression + " AND " + whereSql.substring(5);
		}
	}
	
	/**
	 * 获得批量更新sql
	 * @param clazz 注解了Table的类
	 * @param setSql update的set子句
	 * @param whereSql 附带的where子句
	 * @param extraWhereSql 会放在最后，以满足update子select语句的要求
	 * @return 生成的SQL
	 */
	public static <T> String getUpdateAllSQL(DatabaseTypeEnum databaseType, Class<T> clazz, String setSql, String whereSql,
			String extraWhereSql) {
		StringBuilder sql = new StringBuilder();
		sql.append("UPDATE ");
		
		List<Field> fields = DOInfoReader.getColumns(clazz);
		
		sql.append(getTableName(databaseType, clazz)).append(" ");
		
		if(setSql.trim().toLowerCase().startsWith("set ")) { // 这里必须有trim()
			sql.append(setSql);
		} else {
			sql.append("SET ").append(setSql);
		}
		
		// 加上更新时间和updateValueScript
		for(Field field : fields) {
			Column column = field.getAnnotation(Column.class);

			if(column.setTimeWhenUpdate()) {
				String nowDateTime = PreHandleObject.getNowDateTime(field.getType());
				if (nowDateTime != null) {
					sql.append(",").append(getColumnName(databaseType, column))
						.append("='").append(nowDateTime).append("'");
				}
			}

			if(InnerCommonUtils.isNotBlank(column.updateValueScript())) {
				Object value = ScriptUtils.getValueFromScript(column.ignoreScriptError(), column.updateValueScript());
				if(value != null) {
					sql.append(",").append(getColumnName(databaseType, column)).append("=")
							.append(TypeAutoCast.toSqlValueStr(value, databaseType));
				}
			}
		}
		
		sql.append(autoSetSoftDeleted(databaseType, whereSql, clazz, extraWhereSql));
		return sql.toString();
	}

	/**
	 * 获得自定义更新的sql
	 * @param t 注解了Table的对象
	 * @param values 要update的参数值
	 * @param setSql set子句SQL
	 * @return 生成的SQL
	 */
	public static <T> String getCustomUpdateSQL(DatabaseTypeEnum databaseType, T t, List<Object> values, String setSql) {
		StringBuilder sql = new StringBuilder();
		sql.append("UPDATE ");
		
		List<Field> fields = DOInfoReader.getColumns(t.getClass());
		List<Field> keyFields = DOInfoReader.getKeyColumns(t.getClass());
		
		sql.append(getTableName(databaseType, t.getClass())).append(" ");
		
		if(setSql.trim().toLowerCase().startsWith("set ")) {
			sql.append(setSql);
		} else {
			sql.append("SET ").append(setSql);
		}
		
		// 加上更新时间和casVersion字段、updateValueScript字段
		for(Field field : fields) {
			Column column = field.getAnnotation(Column.class);

			if(column.setTimeWhenUpdate()) {
				String nowDateTime = PreHandleObject.getNowDateTime(field.getType());
				if (nowDateTime != null) {
					sql.append(",").append(getColumnName(databaseType, column))
							.append("='").append(nowDateTime).append("'");
				}
			}

			if(column.casVersion()) {
				Object value = DOInfoReader.getValue(field, t);
				if(value == null) {
					throw new CasVersionNotMatchException("casVersion column value is null");
				}
				long _v;
				if(value instanceof Long) {
					_v = (Long) value;
				} else if (value instanceof Integer) {
					_v = ((Integer) value).longValue();
				} else {
					throw new CasVersionNotMatchException("casVersion column value type must be Integer or Long");
				}
				sql.append(",").append(getColumnName(databaseType, column)).append("=").append(_v + 1);
			}

			if(InnerCommonUtils.isNotBlank(column.updateValueScript())) {
				Object value = ScriptUtils.getValueFromScript(t, column.ignoreScriptError(), column.updateValueScript());
				if(value != null) {
					sql.append(",").append(getColumnName(databaseType, column)).append("=")
							.append(TypeAutoCast.toSqlValueStr(value, databaseType));
				}
			}
		}
		
		List<Object> whereValues = new ArrayList<>();
		String where = "WHERE " + joinWhereAndGetValue(databaseType, keyFields, "AND", whereValues, t);
		
		for(Object value : whereValues) {
			if(value == null) {
				throw new NullKeyValueException();
			}
		}
		values.addAll(whereValues);

		Field casVersionField = DOInfoReader.getCasVersionColumn(t.getClass());
		if(casVersionField != null) {
			List<Field> casVersionFields = new ArrayList<>();
			casVersionFields.add(casVersionField);
			List<Object> casValues = new ArrayList<>();
			String casWhere = joinWhereAndGetValue(databaseType, casVersionFields, "AND", casValues, t);
			if(casValues.size() != 1 || casValues.get(0) == null) {
				throw new CasVersionNotMatchException("casVersion column value is null");
			}
			values.add(casValues.get(0));
			where = where + " AND " + casWhere;
		}
		
		sql.append(autoSetSoftDeleted(databaseType, where, t.getClass()));
		
		return sql.toString();
	}
	
	/**
	 * 获得软删除SQL
	 * @param t 注解了Table的对象
	 * @param values 要传回给调用方的更新值
	 * @return 生成的SQL
	 */
	public static <T> String getSoftDeleteSQL(DatabaseTypeEnum databaseType, T t, Column softDeleteColumn, List<Object> values) {
		StringBuilder sql = new StringBuilder();
		sql.append("UPDATE ");
		sql.append(getTableName(databaseType, t.getClass())).append(" SET ");
		sql.append(getColumnName(databaseType, softDeleteColumn)).append("=").append(softDeleteColumn.softDelete()[1]);

		List<Field> fields = DOInfoReader.getColumns(t.getClass());
		for(Field field : fields) {
			Column column = field.getAnnotation(Column.class);
			// 加上删除时间
			if(column.setTimeWhenDelete()) {
				String nowDateTime = PreHandleObject.getNowDateTime(field.getType());
				if (nowDateTime != null) {
					sql.append(",").append(getColumnName(databaseType, column))
							.append("='").append(nowDateTime).append("'");
				}
			}
			// 处理deleteValueScript
			if(InnerCommonUtils.isNotBlank(column.deleteValueScript())) {
				// 这里不需要再执行deleteValueScript脚本了 ，因为前面preHandleDelete已经执行了
				Object value = DOInfoReader.getValue(field, t);
				if(value != null) {
					sql.append(",").append(getColumnName(databaseType, column))
							.append("=").append(TypeAutoCast.toSqlValueStr(value, databaseType));
				}
			}
		}

		List<Field> keyFields = DOInfoReader.getKeyColumns(t.getClass());
		List<Object> whereValues = new ArrayList<>();
		String where = "WHERE " + joinWhereAndGetValue(databaseType, keyFields, "AND", whereValues, t);
		for(Object value : whereValues) {
			if(value == null) {
				throw new NullKeyValueException();
			}
		}
		values.addAll(whereValues);

		sql.append(autoSetSoftDeleted(databaseType, where, t.getClass()));
		return sql.toString();
	}
	
	/**
	 * 获得自定义删除SQL，给物理删除的
	 */
	public static <T> String getCustomDeleteSQL(DatabaseTypeEnum databaseType, Class<T> clazz, String postSql) {
		return "DELETE FROM " + getTableName(databaseType, clazz) + " " + postSql;
	}

	public static <T> String getCustomSoftDeleteSQL(DatabaseTypeEnum databaseType,
													Class<T> clazz, String postSql, Field softDelete) {
		
		List<Field> fields = DOInfoReader.getColumns(clazz);
		Column softDeleteColumn = softDelete.getAnnotation(Column.class);
		
		StringBuilder sql = new StringBuilder();
		
		sql.append("UPDATE ").append(getTableName(databaseType, clazz));
		sql.append(" SET ").append(getColumnName(databaseType, softDeleteColumn));
		sql.append("=").append(softDeleteColumn.softDelete()[1]);
		
		// 特殊处理@Column setTimeWhenDelete时间
		for(Field field : fields) {
			Column column = field.getAnnotation(Column.class);
			if(column.setTimeWhenDelete()) {
				String nowDateTime = PreHandleObject.getNowDateTime(field.getType());
				if (nowDateTime != null) {
					sql.append(",").append(getColumnName(databaseType, column)).append("='");
					sql.append(nowDateTime).append("'");
				}
			}
		}

		sql.append(autoSetSoftDeleted(databaseType, postSql, clazz));
		
		return sql.toString();
	}

	/**
	 * 获得硬删除SQL
	 */
	public static <T> String getDeleteSQL(DatabaseTypeEnum databaseType, T t, List<Object> values) {
		List<Field> keyFields = DOInfoReader.getKeyColumns(t.getClass());
		
		StringBuilder sql = new StringBuilder();
		
		sql.append("DELETE FROM ");
		sql.append(getTableName(databaseType, t.getClass()));
		
		List<Object> _values = new ArrayList<>();
		String where = "WHERE " + joinWhereAndGetValue(databaseType, keyFields, "AND", _values, t);
		for(Object value : _values) { // 检查key的值是不是null
			if(value == null) {
				throw new NullKeyValueException();
			}
		}
		values.addAll(_values);

		sql.append(where);
		return sql.toString();
	}


	public static String getDeleteWhereSqlByKeyField(DatabaseTypeEnum databaseType, Field keyField) {
		return "where " + getColumnName(databaseType, keyField) + " in (?)";
	}

	/**
	 * 往where sql里面插入AND关系的表达式。
	 * 例如：whereSql为 where a!=3 or a!=2 limit 1
	 *      condExpress为 deleted=0
	 * 那么返回：where (deleted=0 and (a!=3 or a!=2)) limit 1
	 * 
	 * @param whereSql 从where起的sql子句，如果有where必须带上where关键字。
	 * @param condExpression 例如a=?  不带where或and关键字。
	 * @return 注意返回字符串前面没有空格
	 * @throws JSQLParserException SQL解析错误时抛出
	 */
	public static String insertWhereAndExpression(DatabaseTypeEnum databaseType, String whereSql, String condExpression)
			throws JSQLParserException {
		
		if(InnerCommonUtils.isBlank(condExpression)) {
			return whereSql == null ? "" : whereSql;
		}
		if(InnerCommonUtils.isBlank(whereSql)) {
			return "WHERE " + condExpression;
		}
		
		whereSql = whereSql.trim();
		if(!whereSql.toUpperCase().startsWith("WHERE ")) {
			return "WHERE " + condExpression + " " + whereSql;
		}
		
		// 为解决JSqlParse对复杂的condExpression不支持的问题，这里用替换的形式来达到目的
	    String magic = "A" + UUID.randomUUID().toString().replace("-", "");
		
		String selectSql = "select * from dual "; // 辅助where sql解析用
		Statement statement = CCJSqlParserUtil.parse(selectSql + whereSql);
		PlainSelect plainSelect = (PlainSelect) statement;
		
		Expression ce = CCJSqlParserUtil.parseCondExpression(magic);
		Expression oldWhere = plainSelect.getWhere();
		Expression newWhere = new FixedAndExpression(oldWhere, ce);
		plainSelect.setWhere(newWhere);
		
		String result = plainSelect.toString().substring(selectSql.length());
		return result.replace(magic, condExpression);
	}

	public static String autoSetSoftDeleted(DatabaseTypeEnum databaseType, String whereSql, Class<?> clazz) {
		return autoSetSoftDeleted(databaseType, whereSql, clazz, "");
	}

	private static String _getDefaultOrderBy(DatabaseTypeEnum databaseType, Class<?> clazz, String prefix) {
		List<Field> orderColumn = DOInfoReader.getKeyColumnsNoThrowsException(clazz);
		if (orderColumn.isEmpty()) { // 如果没有主键，那么全字段排序
			orderColumn = DOInfoReader.getColumns(clazz);
		}
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < orderColumn.size(); i++) {
			if (i > 0) {
				sb.append(",");
			}
			sb.append(prefix).append(getColumnName(databaseType, orderColumn.get(i)));
		}
		return sb.toString();
	}

	private static String getDefaultOrderBy(DatabaseTypeEnum databaseType, Class<?> clazz) {
		JoinTable joinTable = DOInfoReader.getJoinTable(clazz);
		if (joinTable == null) {
			return "ORDER BY " + _getDefaultOrderBy(databaseType, clazz, "");
		} else {
			Field leftTableField = DOInfoReader.getJoinLeftTable(clazz);
			Field rightTableField = DOInfoReader.getJoinRightTable(clazz);
			JoinLeftTable joinLeftTable = leftTableField.getAnnotation(JoinLeftTable.class);
			JoinRightTable joinRightTable = rightTableField.getAnnotation(JoinRightTable.class);
			String orderBy1 = _getDefaultOrderBy(databaseType, leftTableField.getType(), joinLeftTable.alias() + ".");
			String orderBy2 = _getDefaultOrderBy(databaseType, rightTableField.getType(), joinRightTable.alias() + ".");
			return "ORDER BY " + orderBy1 + "," + orderBy2;
		}
	}

	private static List<OrderByElement> _getDefaultOrderByElement(DatabaseTypeEnum databaseType, Class<?> clazz, String tableName) {
		List<Field> orderColumn = DOInfoReader.getKeyColumnsNoThrowsException(clazz);
		if (orderColumn.isEmpty()) { // 如果没有主键，那么全字段排序
			orderColumn = DOInfoReader.getColumns(clazz);
		}
		List<OrderByElement> list = new ArrayList<>();
		for (Field field : orderColumn) {
			OrderByElement ele = new OrderByElement();
			Column column = field.getAnnotation(Column.class);
			if (InnerCommonUtils.isBlank(column.computed())) {
                net.sf.jsqlparser.schema.Column jsqlparserColumn;
                if (InnerCommonUtils.isBlank(tableName)) {
                    jsqlparserColumn = new net.sf.jsqlparser.schema.Column(getColumnName(databaseType, field));
                } else {
                    jsqlparserColumn = new net.sf.jsqlparser.schema.Column(
                            new net.sf.jsqlparser.schema.Table(tableName), getColumnName(databaseType, field));
                }
				ele.setExpression(jsqlparserColumn);
			} else {
				ele.setExpression(new net.sf.jsqlparser.schema.Column(getColumnName(databaseType, field,
                        InnerCommonUtils.isBlank(tableName) ? "" : (tableName + "_"))));
			}
			list.add(ele);
		}
		return list;
	}
	private static List<OrderByElement> getDefaultOrderByElement(DatabaseTypeEnum databaseType, Class<?> clazz) {
		JoinTable joinTable = DOInfoReader.getJoinTable(clazz);
		if (joinTable == null) {
			return _getDefaultOrderByElement(databaseType, clazz, "");
		} else {
			Field leftTableField = DOInfoReader.getJoinLeftTable(clazz);
			Field rightTableField = DOInfoReader.getJoinRightTable(clazz);
			JoinLeftTable joinLeftTable = leftTableField.getAnnotation(JoinLeftTable.class);
			JoinRightTable joinRightTable = rightTableField.getAnnotation(JoinRightTable.class);
			List<OrderByElement> list = new ArrayList<>();
			list.addAll(_getDefaultOrderByElement(databaseType, leftTableField.getType(), joinLeftTable.alias()));
			list.addAll(_getDefaultOrderByElement(databaseType, rightTableField.getType(), joinRightTable.alias()));
			return list;
		}
	}

	private static List<OrderByElement> getDefaultOrderByGroup(List<Expression> groupByList) {
		List<OrderByElement> list = new ArrayList<>();
		for (Expression expression : groupByList) {
			OrderByElement ele = new OrderByElement();
			ele.setExpression(new net.sf.jsqlparser.schema.Column(expression.getASTNode().jjtGetValue().toString()));
			list.add(ele);
		}
		return list;
	}

	/**
	 * 移除whereSql中的limit子句；检查并加上order by子句
	 */
	public static String removeLimitAndAddOrder(DatabaseTypeEnum databaseType,
												String whereSql, boolean autoAddOrderForPagination, Class<?> clazz) {
		// 当查询条件是空字符串时，默认带上order by主键
		if (InnerCommonUtils.isBlank(whereSql) && autoAddOrderForPagination) {
			return getDefaultOrderBy(databaseType, clazz);
		}

		String selectSql = "SELECT * FROM dual "; // 辅助where sql解析用，这个大小写不能改动！
		Statement statement;
		try {
			statement = CCJSqlParserUtil.parse(selectSql + whereSql);
		} catch (JSQLParserException e) {
			LOGGER.error("fail to parse sql:{}", whereSql, e);
			return whereSql;
		}
		boolean isChange = false;
		PlainSelect plainSelect = (PlainSelect) statement;

		// 移除limit
		Limit limit = plainSelect.getLimit();
		if (limit != null) {
			plainSelect.setLimit(null);
			isChange = true;
		}

		// 自动加order by
		if (autoAddOrderForPagination) {
			List<OrderByElement> orderBy = plainSelect.getOrderByElements();
			GroupByElement groupBy = plainSelect.getGroupBy();
			ExpressionList groupBys = groupBy == null ? null : groupBy.getGroupByExpressionList();
			List<Expression> groupByList = groupBys == null ? null : groupBys.getExpressions();
			if (orderBy == null || orderBy.isEmpty()) {
				if (groupByList == null || groupByList.isEmpty()) {
					plainSelect.setOrderByElements(getDefaultOrderByElement(databaseType, clazz));
				} else {
					plainSelect.setOrderByElements(getDefaultOrderByGroup(groupByList));
				}
				isChange = true;
			} else { // 如果用户自己指定了order by，那么不处理
				if (groupByList != null) {
					// 对于有group的情况，检查一下order by字段是否完成包含了group by字段
					for (Expression groupName : groupByList) {
						String name = groupName.getASTNode().jjtGetValue().toString();
						boolean isFound = false;
						for (OrderByElement order : orderBy) {
							if (order.getExpression().getASTNode().getClass().toString().equals(name)) {
								isFound = true;
								break;
							}
						}
						if (!isFound) {
							LOGGER.warn("class:{} postSql:[{}], group by field:{} not in order by list,"
											+ " it may cause unstable pagination result.",
									clazz, whereSql, name);
						}
					}
				}
			}
		}

		if (isChange) {
			String sql = plainSelect.toString();
			if (sql.startsWith(selectSql)) {
				return sql.substring(selectSql.length());
			} else {
				LOGGER.error("fail to remove limit and handle order by for sql:{}", whereSql);
				return whereSql;
			}
		} else {
			return whereSql; // 没变化
		}
	}

	/**
	 * 如果sql以;结尾，那么移除该分号，返回移除完的sql
	 */
	public static String removeEndSemicolon(String sql) {
		if (sql == null) {
			return "";
		}

		int i = sql.length() - 1;
		// 从末尾向前遍历，跳过所有空白字符
		while (i >= 0 && Character.isWhitespace(sql.charAt(i))) {
			i--;
		}
		// 检查最后一个非空白字符是否为';'
		if (i >= 0 && sql.charAt(i) == ';') {
			return sql.substring(0, i);
		}
		return sql; // 不处理
	}

	/**
	 * 自动为【最后】where sql字句加上软删除查询字段。
	 * 说明：不支持virtualTable虚拟表。
	 *
	 * @param whereSql 如果有where条件的，【必须】带上where关键字；如果是group by或空的字符串或null都可以
	 * @param clazz 要操作的DO类
	 * @param extraWhere 附带的where语句，会加进去，不能带where关键字，仅能是where的条件字句，该子句会放到最后
	 * @return 无论如何前面会加空格，更安全
	 */
	public static String autoSetSoftDeleted(DatabaseTypeEnum databaseType, String whereSql, Class<?> clazz, String extraWhere) {
		if (whereSql == null) {
			whereSql = "";
		}
		extraWhere = extraWhere == null ? "" : extraWhere;
		if(InnerCommonUtils.isNotBlank(extraWhere)) {
			extraWhere = "(" + extraWhere + ")";
		}
		
		String deletedExpression = "";
		
		// 处理join方式clazz
		JoinTable joinTable = DOInfoReader.getJoinTable(clazz);
		if(joinTable != null) {
			Field leftTableField = DOInfoReader.getJoinLeftTable(clazz);
			Field rightTableField = DOInfoReader.getJoinRightTable(clazz);
			
			JoinLeftTable joinLeftTable = leftTableField.getAnnotation(JoinLeftTable.class);
			JoinRightTable joinRightTable = rightTableField.getAnnotation(JoinRightTable.class);
			
			Field softDeleteT1 = DOInfoReader.getSoftDeleteColumn(leftTableField.getType());
			Field softDeleteT2 = DOInfoReader.getSoftDeleteColumn(rightTableField.getType());
			
			if(softDeleteT1 == null && softDeleteT2 == null) {
				try {
					return " " + insertWhereAndExpression(databaseType, whereSql, extraWhere);
				} catch (JSQLParserException e) {
					LOGGER.error("Bad sql syntax,whereSql:{},deletedExpression:{}",
							whereSql, deletedExpression, e);
					throw new BadSQLSyntaxException(e);
				}
			}
			
			StringBuilder deletedExpressionSb = new StringBuilder();
			if(softDeleteT1 != null) {
				Column softDeleteColumn = softDeleteT1.getAnnotation(Column.class);
				String columnName = getColumnName(databaseType, softDeleteColumn);
				if(joinTable.joinType() == JoinTypeEnum.RIGHT_JOIN) {
					deletedExpressionSb.append("(").append(joinLeftTable.alias()).append(".")
							.append(columnName).append("=").append(softDeleteColumn.softDelete()[0])
					   .append(" or ").append(joinLeftTable.alias()).append(".")
					   .append(columnName).append(" is null)");
				} else {
					deletedExpressionSb.append(joinLeftTable.alias()).append(".")
							.append(columnName).append("=").append(softDeleteColumn.softDelete()[0]);
				}
			}
			
			if(softDeleteT2 != null) {
				if(softDeleteT1 != null) {
					deletedExpressionSb.append(" AND ");
				}
				Column softDeleteColumn = softDeleteT2.getAnnotation(Column.class);
				String columnName = getColumnName(databaseType, softDeleteColumn);
				if(joinTable.joinType() == JoinTypeEnum.LEFT_JOIN) {
					deletedExpressionSb.append("(").append(joinRightTable.alias()).append(".")
							.append(columnName).append("=").append(softDeleteColumn.softDelete()[0])
					    .append(" or ").append(joinRightTable.alias()).append(".")
					    .append(columnName).append(" is null)");
				} else {
					deletedExpressionSb.append(joinRightTable.alias()).append(".")
							.append(columnName).append("=").append(softDeleteColumn.softDelete()[0]);
				}
			}
			
			deletedExpression = deletedExpressionSb.toString();		
		} else {
			Field softDelete = DOInfoReader.getSoftDeleteColumn(clazz);
			if(softDelete == null) {
				try {
					return " " + insertWhereAndExpression(databaseType, whereSql, extraWhere);
				} catch (JSQLParserException e) {
					LOGGER.error("Bad sql syntax,whereSql:{},deletedExpression:{}",
							whereSql, deletedExpression, e);
					throw new BadSQLSyntaxException(e);
				}
			}
			
			Column softDeleteColumn = softDelete.getAnnotation(Column.class);
			deletedExpression = getColumnName(databaseType, softDeleteColumn) + "="
			                        + softDeleteColumn.softDelete()[0];
		}
		
		try {
			if(!extraWhere.isEmpty()) {
				deletedExpression = "(" + deletedExpression + " and " + extraWhere + ")";
			}
			return " " + SQLUtils.insertWhereAndExpression(databaseType, whereSql, deletedExpression);
		} catch (JSQLParserException e) {
			LOGGER.error("Bad sql syntax,whereSql:{},deletedExpression:{}",
					whereSql, deletedExpression, e);
			throw new BadSQLSyntaxException(e);
		}
	}
	
	/**
	 * 行锁子句的匹配模式，匹配postSql【末尾】的行锁子句，例如：
	 * for update、for update nowait、for update skip locked、for update of t_student nowait、
	 * for share（PostgreSQL的for no key update、for key share同理）、lock in share mode等。
	 * <br>
	 * 说明：MySQL/PostgreSQL都要求行锁子句位于order by/limit之后、整条select语句的最后，
	 * 因此带limit的查询方法在拼凑order by/limit之前，需要先用extractLockingClause将行锁子句摘出来，
	 * 待limit拼完后再拼回去；而计数查询则应直接移除行锁子句（行锁子句不能出现在子查询中，计数本身也不需要加锁）。
	 */
	private static final Pattern LOCKING_CLAUSE_PATTERN = Pattern.compile(
			"\\b(FOR\\s+(?:NO\\s+KEY\\s+UPDATE|UPDATE|KEY\\s+SHARE|SHARE)"
					+ "(?:\\s+OF\\s+[\\w`\"\\.]+(?:\\s*,\\s*[\\w`\"\\.]+)*)?"
					+ "(?:\\s+(?:NOWAIT|SKIP\\s+LOCKED))?"
					+ "|LOCK\\s+IN\\s+SHARE\\s+MODE)\\s*;?\\s*$",
			Pattern.CASE_INSENSITIVE);

	/**
	 * 提取postSql末尾的行锁子句（例如for update），保持用户书写的原文（含大小写）。
	 * @param postSql 从where开始的子句
	 * @return 行锁子句；postSql为空或末尾没有行锁子句时返回空字符串
	 */
	public static String extractLockingClause(String postSql) {
		if (InnerCommonUtils.isBlank(postSql)) {
			return "";
		}
		Matcher matcher = LOCKING_CLAUSE_PATTERN.matcher(postSql);
		return matcher.find() ? matcher.group(1).trim() : "";
	}

	/**
	 * 移除postSql末尾的行锁子句（例如for update）。
	 * @param postSql 从where开始的子句
	 * @return 移除行锁子句后的postSql；没有行锁子句时原样返回（含postSql为null的情况）
	 */
	public static String removeLockingClause(String postSql) {
		if (InnerCommonUtils.isBlank(postSql)) {
			return postSql;
		}
		Matcher matcher = LOCKING_CLAUSE_PATTERN.matcher(postSql);
		if (matcher.find()) {
			return postSql.substring(0, matcher.start(1)).trim();
		}
		return postSql;
	}

	/**
	 * 拼凑limit字句。前面有空格。
	 * @param offset 可以为null
	 * @param limit 不能为null
	 * @return 生成的SQL
	 */
	public static String genLimitSQL(DatabaseTypeEnum databaseType, Integer offset, Integer limit) {
		StringBuilder sb = new StringBuilder();
		if (limit != null) {
			sb.append(" LIMIT ");
			sb.append(limit);
			if(offset != null) {
				sb.append(" OFFSET ").append(offset);
			}
		}
		return sb.toString();
	}

	/**
	 * 拿到computed SQL在特性开关的情况下的返回值。说明：调用此方法请确保计算列是非空的。
	 * @param column 列注解
	 * @param features 特性开关map
	 * @return 返回计算列的结果SQL
	 */
	public static String getComputedColumn(DatabaseTypeEnum databaseType, Column column, Map<FeatureEnum, Boolean> features) {
		String computed = column.computed();

		Boolean autoSumNullToZero = features.get(FeatureEnum.AUTO_SUM_NULL_TO_ZERO);
		if (autoSumNullToZero != null && autoSumNullToZero) {
			String computedLower = computed.toLowerCase().trim();
			if (computedLower.startsWith("sum(") && computedLower.endsWith(")")) {
				computed = "COALESCE(" + computed + ",0)";
			}
		}

		return computed;
	}

	/**
	 * 判断postSql是否包含了limit子句
	 * @param postSql 从where开始的子句
	 * @return 是返回true，否返回false；如果解析异常返回false
	 */
	public static boolean isContainsLimit(String postSql) throws JSQLParserException {
		Boolean result = containsLimitCache.get(postSql);
		if (result != null) {
			return result;
		}

		String selectSql = "select * from dual "; // 辅助where sql解析用

		Statement statement = CCJSqlParserUtil.parse(selectSql + postSql);
		PlainSelect plainSelect = (PlainSelect) statement;
		Limit limit = plainSelect.getLimit();
		boolean isContainsLimit = limit != null;
		containsLimitCache.put(postSql, isContainsLimit); // 这里能用缓存是因为该postSql来自于注解，数量固定
		return isContainsLimit;
	}

	private static final Map<String, Boolean> containsLimitCache = new ConcurrentHashMap<>();

	/**
	 * 拼凑字段逗号,分隔子句（用于select）。会处理computed的@Column字段
	 */
    private static String joinColumnForSelect(DatabaseTypeEnum databaseType, List<Field> fields, String fieldPrefix, Map<FeatureEnum, Boolean> features) {
		String sep = ",";
		fieldPrefix = fieldPrefix == null ? "" : fieldPrefix.trim();

		StringBuilder sb = new StringBuilder();
		for(Field field : fields) {
			Column column = field.getAnnotation(Column.class);

			if(InnerCommonUtils.isNotBlank(column.computed())) {
				// 计算列 value 不要带表别名。表达式不会自动加表别名，需自行写 t1.列名。
				// Join 时 AS 别名为 表别名_value，引用该计算列时使用这个名称。
				sb.append("(").append(SQLUtils.getComputedColumn(databaseType, column, features)).append(") AS ")
						.append(getColumnName(databaseType, column, fieldPrefix.replace(".", "_"))).append(sep);
			} else {
				if (fieldPrefix.isEmpty()) {
					String columnName = getColumnName(databaseType, column);
					String asName = column.value();
					int length = columnName.length();
					if (length > 2 && Objects.equals(columnName.substring(1, length - 1), asName)) { // 尽量减少AS写法
						sb.append(columnName).append(sep);
					} else {
						sb.append(columnName).append(" AS \"").append(asName).append("\"").append(sep);
					}
				} else {
					// 非计算列的话，表的别名要放在列名外边
					sb.append(fieldPrefix).append(getColumnName(databaseType, column))
							.append(" AS \"").append(fieldPrefix).append(column.value()).append("\"")
							.append(sep);
				}
			}
		}
		int len = sb.length();
		return len == 0 ? "" : sb.substring(0, len - 1);
    }
	
	/**
	 * 拼凑where子句，并把需要的参数写入到values中。返回sql【不】包含where关键字
	 * 
	 * @param fields 注解了Column的field
	 * @param logicOperate 操作符，例如AND
	 * @param values where条件的参数值
	 */
	private static String joinWhereAndGetValue(DatabaseTypeEnum databaseType, List<Field> fields,
			String logicOperate, List<Object> values, Object obj) {
		StringBuilder sb = new StringBuilder();
		int fieldSize = fields.size();
		for(int i = 0; i < fieldSize; i++) {
			Column column = fields.get(i).getAnnotation(Column.class);
			sb.append(getColumnName(databaseType, column)).append("=?");
			if(i < fieldSize - 1) {
				sb.append(" ").append(logicOperate).append(" ");
			}
			Object val = DOInfoReader.getValue(fields.get(i), obj);
			if(val != null && column.isJSON()) {
				val = NimbleOrmJSON.toJson(val);
			}
			if (val != null && databaseType == DatabaseTypeEnum.CLICKHOUSE
					&& fields.get(i).getType().equals(byte[].class) && val instanceof byte[]) {
				val = InnerCommonUtils.encodeBase64((byte[])val);
			}

			values.add(val);
		}
		return sb.toString();
	}
	
	/**
	 * 拼凑where子句。返回sql【不】包含where关键字
	 * @param logicOperate 操作符，例如AND
	 */
	private static String joinWhere(DatabaseTypeEnum databaseType, List<Field> fields, String logicOperate) {
		StringBuilder sb = new StringBuilder();
		int fieldSize = fields.size();
		for(int i = 0; i < fieldSize; i++) {
			Column column = fields.get(i).getAnnotation(Column.class);
			sb.append(getColumnName(databaseType, column)).append("=?");
			if(i < fieldSize - 1) {
				sb.append(" ").append(logicOperate).append(" ");
			}
		}
		return sb.toString();
	}

	/**
	 * 获得指定字段拼凑而成的插入列，例如(name,age)。
	 * @param fields 由调用方保证有Column注解且没有computed值
	 */
	private static void appendInsertColumnSql(DatabaseTypeEnum databaseType, StringBuilder sb, List<Field> fields) {
		sb.append("(");
		if (fields != null) {
			for(int i = 0; i < fields.size(); i++) {
				if (i > 0) {
					sb.append(",");
				}
				Field field = fields.get(i);
				Column column = field.getAnnotation(Column.class);
				appendColumnName(databaseType, sb, column.value());
			}
		}
		sb.append(")");
	}
    
    /**
     * 拼凑字段逗号,分隔子句（用于insert），并把参数obj的值放到values中。会排除掉computed的@Column字段
     *
     * @param values 不应该为null
     * @param obj 不应该为null
     * @param isWithNullValue 是否把null值放到values中
     */
	private static String joinAndGetValueForInsert(DatabaseTypeEnum databaseType, List<Field> fields, String sep,
			List<Object> values, Object obj, boolean isWithNullValue) {
		if(values == null || obj == null) {
			throw new InvalidParameterException("joinAndGetValueForInsert require values and obj");
		}

    	StringBuilder sb = new StringBuilder();
    	for(Field field : fields) {
    		Column column = field.getAnnotation(Column.class);
    		if(InnerCommonUtils.isNotBlank(column.computed())) {
    			continue; // insert不加入computed字段
    		}

			Object value = DOInfoReader.getValue(field, obj);
			if(value != null && column.isJSON()) {
				value = NimbleOrmJSON.toJson(value);
			}
			if (value != null && databaseType == DatabaseTypeEnum.CLICKHOUSE &&
					field.getType().equals(byte[].class) && value instanceof byte[]) {
				value = InnerCommonUtils.encodeBase64((byte[])value);
			}

			if(isWithNullValue) {
				// 如果是主键，且为null，那么不加入该column
				if (field.getAnnotation(Column.class).isKey() && value == null) {
					continue;
				}
                values.add(value);
			} else {
				if(value == null) {
					continue; // 不加入该column
				} else {
					values.add(value);
				}
			}
    		
        	sb.append(getColumnName(databaseType, column)).append(sep);
    	}
    	int len = sb.length();
    	return len == 0 ? "" : sb.substring(0, len - 1);
	}
	
	/**
	 * 例如：str=?,times=3,sep=,  返回 ?,?,?
	 */
    private static String join(String str, int times, String sep) {
    	StringBuilder sb = new StringBuilder();
    	for(int i = 0; i < times; i++) {
    		sb.append(str);
    		if(i < times - 1) {
    			sb.append(sep);
    		}
    	}
    	return sb.toString();
    }
    
	/**
	 * 拼凑set子句，将会处理casVersion的字段自动+1
	 * @param withNull 当为true时，如果field的值为null，也加入
	 */
	private static String joinSetAndGetValue(DatabaseTypeEnum databaseType, List<Field> fields,
			List<Object> values, Object obj, boolean withNull) {
		StringBuilder sb = new StringBuilder();
		for (Field field : fields) {
			Column column = field.getAnnotation(Column.class);
			Object value = DOInfoReader.getValue(field, obj);
			if (column.casVersion()) {
				if (value == null) {
					throw new CasVersionNotMatchException("casVersion column value is null");
				}
				long _v;
				if (value instanceof Long) {
					_v = (Long) value;
				} else if (value instanceof Integer) {
					_v = ((Integer) value).longValue();
				} else {
					throw new CasVersionNotMatchException("casVersion column type must be Integer or Long");
				}
				sb.append(getColumnName(databaseType, column)).append("=").append(_v + 1).append(",");
			} else {
				if (value != null && column.isJSON()) {
					value = NimbleOrmJSON.toJson(value);
				}
				if (value != null && databaseType == DatabaseTypeEnum.CLICKHOUSE
						&& field.getType().equals(byte[].class) && value instanceof byte[]) {
					value = InnerCommonUtils.encodeBase64((byte[]) value);
				}

				if (withNull || value != null) {
					sb.append(getColumnName(databaseType, column)).append("=?,");
					values.add(value);
				}
			}
		}
		return sb.length() == 0 ? "" : sb.substring(0, sb.length() - 1);
	}

	private static String getEscapeChar(DatabaseTypeEnum databaseType) {
		return databaseType == DatabaseTypeEnum.POSTGRESQL ? "\"" : "`";
	}

	private static String getTableName(DatabaseTypeEnum databaseType, Class<?> clazz) {
		String tableName = DBHelperContext.getTableName(clazz);
		if (InnerCommonUtils.isBlank(tableName)) {
			tableName = DOInfoReader.getTable(clazz).value();
		}

		if (InnerCommonUtils.isBlank(tableName)) {
			throw new NoTableNameException("table name is blank, class:" + clazz.getName());
		}

		String escape = getEscapeChar(databaseType);
		if (tableName.startsWith(escape) && tableName.endsWith(escape)) { // 已经自己加了转义符，则不处理
			return tableName;
		}

		if (tableName.contains(".")) {
			return tableName;
		}

		return escape + tableName + escape;
	}

	private static String getTableName(DatabaseTypeEnum databaseType, String tableName) {
		String escape = getEscapeChar(databaseType);
		return escape + tableName + escape;
	}

	private static void appendTableName(DatabaseTypeEnum databaseType, StringBuilder sb, Class<?> clazz) {
		String tableName = getTableName(databaseType, clazz);
		sb.append(tableName);
	}

	private static String getColumnName(DatabaseTypeEnum databaseType, Column column, String prefix) {
		return getColumnName(databaseType, column.value(), prefix);
	}

	private static String getColumnName(DatabaseTypeEnum databaseType, Column column) {
		return getColumnName(databaseType, column.value());
	}

	/**返回字段名称，重要: 请自行确保field上有注解了@Column*/
	private static String getColumnName(DatabaseTypeEnum databaseType, Field field) {
		return getColumnName(databaseType, field.getAnnotation(Column.class));
	}

	private static String getColumnName(DatabaseTypeEnum databaseType, Field field, String prefix) {
		return getColumnName(databaseType, field.getAnnotation(Column.class), prefix);
	}

	public static String getColumnName(DatabaseTypeEnum databaseType, String columnName) {
		String escape = getEscapeChar(databaseType);
		return escape + columnName + escape;
	}

	private static String getColumnName(DatabaseTypeEnum databaseType, String columnName, String prefix) {
		String escape = getEscapeChar(databaseType);
		return escape + prefix + columnName + escape;
	}

	private static void appendColumnName(DatabaseTypeEnum databaseType, StringBuilder sb, String columnName) {
		String escape = getEscapeChar(databaseType);
		sb.append(escape).append(columnName).append(escape);
	}

}
