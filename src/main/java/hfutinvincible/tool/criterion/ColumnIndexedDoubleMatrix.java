package hfutinvincible.tool.criterion;

import com.google.common.collect.BiMap;
import com.google.common.collect.HashBiMap;
import org.jblas.DoubleMatrix;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public class ColumnIndexedDoubleMatrix {

    private final int numRows;
    private final BiMap<String, Integer> columnIndexMap;
    private final List<DoubleMatrix> columns = new ArrayList<>();

    public ColumnIndexedDoubleMatrix(int numRows) {
        this.numRows = numRows;
        this.columnIndexMap = HashBiMap.create();
    }

    public <T> ColumnIndexedDoubleMatrix addColumn(
            @Nonnull T columnObj,
            @Nonnull DoubleMatrix columnVector
    ) {
        requireColumnShape(columnVector);
        columnIndexMap.put(columnObj.toString(), columns.size());
        columns.add(columnVector.dup());
        return this;
    }

    public int getColumnNum() {
        return columns.size();
    }

    public int getRowNum() {
        return numRows;
    }

    public Set<String> getColumnNames() {
        return Set.copyOf(columnIndexMap.keySet());
    }

    /**
     * 获得列下标对应的列名
     */
    @Nonnull
    public String getColumnName(int columnIndex) {
        return columnIndexMap.inverse().get(columnIndex);
    }

    /**
     * 获得列名对应的列下标
     */
    @Nullable
    public Integer getColumnIndex(String columnName) {
        return columnIndexMap.get(columnName);
    }

    public ColumnIndexedDoubleMatrix addColumns(@Nonnull Map<?, DoubleMatrix> columns) {
        for (Map.Entry<?, DoubleMatrix> column : columns.entrySet()) {
            String columnName = column.getKey().toString();
            DoubleMatrix columnVector = column.getValue();
            addColumn(columnName, columnVector);
        }
        return this;
    }

    public <T> double get(int rowIndex, @Nonnull T columnObj) {
        Integer columnIndex = columnIndexMap.get(columnObj.toString());
        if (columnIndex == null)
            throw new IllegalArgumentException("invalid column name " + columnObj);
        return get(rowIndex, columnIndex.intValue());
    }

    public double get(int rowIndex, int columnIndex) {
        return columns.get(columnIndex).get(rowIndex);
    }

    public <T> DoubleMatrix getColumn(@Nonnull T columnObj) {
        Integer columnIndex = columnIndexMap.get(columnObj.toString());
        if (columnIndex == null)
            throw new IllegalArgumentException("invalid column name " + columnObj);
        return getColumn(columnIndex.intValue());
    }

    public DoubleMatrix getColumn(int columnIndex) {
        return columns.get(columnIndex).dup();
    }

    public <T> void setColumn(
            @Nonnull T columnObj,
            @Nonnull Function<DoubleMatrix, DoubleMatrix> remappingFunction
    ) {
        Integer columnIndex = columnIndexMap.get(columnObj.toString());
        if (columnIndex == null)
            throw new IllegalArgumentException("invalid column name " + columnObj.toString());
        DoubleMatrix column = columns.get(columnIndex);
        column.putColumn(0, remappingFunction.apply(column.dup()));
    }

    private void requireColumnShape(DoubleMatrix vector) {
        if (vector.columns != 1 || vector.rows != numRows) {
            throw new IllegalArgumentException("Expected a column with " + numRows + " rows");
        }
    }
}
